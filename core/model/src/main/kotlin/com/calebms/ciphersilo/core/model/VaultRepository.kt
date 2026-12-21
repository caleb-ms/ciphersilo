package com.calebms.ciphersilo.core.model

import kotlinx.coroutines.flow.Flow

/**
 * High-level repository contract consumed by `:feature:*` modules.
 * Local SQLite cache (Room) serves reads immediately; remote encrypted journals are the source of truth.
 */
interface VaultRepository {
    fun observeSyncState(): Flow<SyncState>

    fun observeFolders(parentId: String?): Flow<List<VaultFolder>>

    fun observeFiles(folderId: String): Flow<List<VaultFile>>

    fun observeBackupRules(): Flow<List<BackupRule>>

    fun observeTransferQueue(): Flow<List<TransferTask>>

    fun observeUsageSummary(timeframe: UsageTimeframe): Flow<UsageSummary>

    fun observeConnectedDevices(): Flow<List<DeviceProfile>>

    suspend fun getMainRootFolder(): CipherSiloResult<VaultFolder>

    suspend fun createFolder(parentId: String, name: String): CipherSiloResult<VaultFolder>

    suspend fun renameFolder(folderId: String, newName: String): CipherSiloResult<VaultFolder>

    suspend fun summarizeFolderDeletion(folderId: String): CipherSiloResult<FolderDeletionSummary>

    suspend fun deleteFolder(folderId: String): CipherSiloResult<Unit>

    suspend fun moveFiles(fileIds: List<String>, targetFolderId: String): CipherSiloResult<Unit>

    /** Explicit user-initiated deletion from the Vault tab only (local deletes never call this). */
    suspend fun deleteFiles(fileIds: List<String>): CipherSiloResult<Unit>

    suspend fun upsertBackupRule(rule: BackupRule): CipherSiloResult<Unit>

    suspend fun deleteBackupRule(ruleId: String): CipherSiloResult<Unit>

    suspend fun enqueueManualUploads(
        localUris: List<String>,
        targetFolderId: String
    ): CipherSiloResult<List<TransferTask>>

    suspend fun enqueueDownloads(fileIds: List<String>): CipherSiloResult<List<TransferTask>>

    suspend fun pauseTransfer(taskId: String): CipherSiloResult<Unit>

    suspend fun cancelTransfer(taskId: String): CipherSiloResult<Unit>

    suspend fun triggerSyncNow(): CipherSiloResult<Unit>

    suspend fun pauseSync(): CipherSiloResult<Unit> = CipherSiloResult.Success(Unit)

    suspend fun rebuildLocalIndexFromBucket(): CipherSiloResult<Unit>

    suspend fun refreshVaultFromBucket(): CipherSiloResult<Unit> = CipherSiloResult.Success(Unit)
}
