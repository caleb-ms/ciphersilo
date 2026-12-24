package com.calebms.ciphersilo.core.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

data class VaultStorageTotals(
    val totalFiles: Long,
    val totalPlainBytes: Long,
    val totalEncryptedBytes: Long
)

data class UsageLedgerTotals(
    val classAOps: Long,
    val classBOps: Long,
    val freeOps: Long,
    val bytesUploaded: Long,
    val bytesDownloaded: Long
)

@Dao
interface FolderDao {
    @Query("SELECT * FROM folders WHERE isDeleted = 0 AND parentId IS :parentId ORDER BY isMainRoot DESC, name ASC")
    fun observeActiveChildren(parentId: String?): Flow<List<FolderEntity>>

    @Query("SELECT * FROM folders WHERE isDeleted = 0 ORDER BY isMainRoot DESC, name ASC")
    fun observeAllActive(): Flow<List<FolderEntity>>

    @Query("SELECT * FROM folders WHERE folderId = :folderId LIMIT 1")
    suspend fun getById(folderId: String): FolderEntity?

    @Query("SELECT * FROM folders WHERE isMainRoot = 1 AND isDeleted = 0 LIMIT 1")
    suspend fun getMainRoot(): FolderEntity?

    @Query("SELECT * FROM folders")
    suspend fun getAllIncludingDeleted(): List<FolderEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(folder: FolderEntity)

    @Query("DELETE FROM folders")
    suspend fun clearAll()
}

@Dao
interface FileDao {
    @Query("SELECT * FROM files WHERE isDeleted = 0 AND folderId = :folderId ORDER BY originalCreatedAt DESC, displayName ASC")
    fun observeActiveInFolder(folderId: String): Flow<List<FileEntity>>

    @Query("SELECT * FROM files WHERE isDeleted = 0 ORDER BY originalCreatedAt DESC, displayName ASC")
    fun observeAllActive(): Flow<List<FileEntity>>

    @Query("SELECT * FROM files WHERE fileId = :fileId LIMIT 1")
    suspend fun getById(fileId: String): FileEntity?

    @Query("SELECT * FROM files WHERE isDeleted = 0 AND contentHash = :contentHashHex LIMIT 1")
    suspend fun findActiveByContentHash(contentHashHex: String): FileEntity?

    @Query("SELECT * FROM files")
    suspend fun getAllIncludingDeleted(): List<FileEntity>

    @Query("SELECT COUNT(*) FROM files WHERE isDeleted = 0 AND blobId = :blobId")
    suspend fun countActiveReferencesToBlob(blobId: String): Int

    @Query(
        """
        SELECT COUNT(*) AS totalFiles,
               COALESCE(SUM(plainSizeBytes), 0) AS totalPlainBytes,
               COALESCE(SUM(encryptedSizeBytes), 0) AS totalEncryptedBytes
        FROM files
        WHERE isDeleted = 0
        """
    )
    fun observeStorageTotals(): Flow<VaultStorageTotals>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(file: FileEntity)

    @Query("DELETE FROM files")
    suspend fun clearAll()
}

@Dao
interface BackupRuleDao {
    @Query("SELECT * FROM backup_rules ORDER BY createdAt ASC")
    fun observeAll(): Flow<List<BackupRuleEntity>>

    @Query("SELECT * FROM backup_rules")
    suspend fun getAll(): List<BackupRuleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: BackupRuleEntity)

    @Query("DELETE FROM backup_rules WHERE ruleId = :ruleId")
    suspend fun deleteById(ruleId: String)
}

@Dao
interface TransferQueueDao {
    @Query("SELECT * FROM transfer_queue ORDER BY createdAt ASC")
    fun observeAll(): Flow<List<TransferQueueEntity>>

    @Query("SELECT * FROM transfer_queue WHERE taskId = :taskId LIMIT 1")
    suspend fun getById(taskId: String): TransferQueueEntity?

    @Query("SELECT * FROM transfer_queue WHERE status IN ('QUEUED', 'RUNNING') ORDER BY createdAt ASC")
    suspend fun getPendingTasks(): List<TransferQueueEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(task: TransferQueueEntity)

    @Query("DELETE FROM transfer_queue WHERE taskId = :taskId")
    suspend fun deleteById(taskId: String)
}

@Dao
interface UsageLedgerDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(event: UsageLedgerEntity)

    @Query(
        """
        SELECT
            COALESCE(SUM(CASE WHEN opClass = 'CLASS_A' THEN 1 ELSE 0 END), 0) AS classAOps,
            COALESCE(SUM(CASE WHEN opClass = 'CLASS_B' THEN 1 ELSE 0 END), 0) AS classBOps,
            COALESCE(SUM(CASE WHEN opClass = 'FREE' THEN 1 ELSE 0 END), 0) AS freeOps,
            COALESCE(SUM(bytesUp), 0) AS bytesUploaded,
            COALESCE(SUM(bytesDown), 0) AS bytesDownloaded
        FROM usage_ledger
        WHERE timestamp >= :sinceEpochMs
        """
    )
    fun observeTotalsSince(sinceEpochMs: Long): Flow<UsageLedgerTotals>
}

@Dao
interface PendingJournalOpDao {
    @Query("SELECT * FROM pending_journal_ops ORDER BY createdAt ASC, opId ASC")
    suspend fun getAllOrdered(): List<PendingJournalOpEntity>

    @Query("SELECT COUNT(*) FROM pending_journal_ops")
    fun observeCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(op: PendingJournalOpEntity)

    @Query("DELETE FROM pending_journal_ops WHERE opId IN (:opIds)")
    suspend fun deleteByIds(opIds: List<String>)
}

@Dao
interface SyncWatermarkDao {
    @Query("SELECT * FROM sync_watermarks WHERE deviceId = :deviceId LIMIT 1")
    suspend fun getByDeviceId(deviceId: String): SyncWatermarkEntity?

    @Query("SELECT * FROM sync_watermarks")
    suspend fun getAll(): List<SyncWatermarkEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(watermark: SyncWatermarkEntity)

    @Query("DELETE FROM sync_watermarks")
    suspend fun clearAll()
}

@Dao
interface DeviceProfileDao {
    @Query("SELECT * FROM devices ORDER BY lastSyncEpochMs DESC")
    fun observeAll(): Flow<List<DeviceProfileEntity>>

    @Query("SELECT * FROM devices WHERE deviceId = :deviceId LIMIT 1")
    suspend fun getByDeviceId(deviceId: String): DeviceProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: DeviceProfileEntity)

    @Query("DELETE FROM devices WHERE deviceId = :deviceId")
    suspend fun deleteByDeviceId(deviceId: String)

    @Query("DELETE FROM devices")
    suspend fun clearAll()
}
