package com.calebms.ciphersilo.core.model

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** Immutable snapshot of prior folder assignments enabling offline-safe Undo moves. */
data class MoveUndoToken(
    val previousFolderByFileId: Map<String, String>
)

data class LocalReconciliationSummary(
    val matchedCount: Int,
    val downgradedCount: Int,
    val remainingCloudOnlyCount: Int
)

data class EnqueueDownloadOutcome(
    val queuedTasks: List<TransferTask>,
    val alreadyLocalCount: Int
)

/**
 * High-level repository contract consumed by `:feature:*` modules.
 * Local SQLite cache (Room) serves reads immediately; remote encrypted journals are the source of truth.
 */
interface VaultRepository {
    fun observeSyncState(): Flow<SyncState>

    fun observeFolders(parentId: String?): Flow<List<VaultFolder>>

    fun observeAllFolders(): Flow<List<VaultFolder>> = observeFolders(null)

    fun observeFiles(folderId: String): Flow<List<VaultFile>>

    fun observeAllFiles(): Flow<List<VaultFile>> = flowOf(emptyList())

    fun observeBackupRules(): Flow<List<BackupRule>>

    fun observeTransferQueue(): Flow<List<TransferTask>>

    fun observeUsageSummary(timeframe: UsageTimeframe): Flow<UsageSummary>

    fun observeConnectedDevices(): Flow<List<DeviceProfile>>

    suspend fun getMainRootFolder(): CipherSiloResult<VaultFolder>

    suspend fun createFolder(parentId: String, name: String): CipherSiloResult<VaultFolder>

    suspend fun renameFolder(folderId: String, newName: String): CipherSiloResult<VaultFolder>

    suspend fun moveFolder(folderId: String, newParentId: String): CipherSiloResult<VaultFolder> =
        CipherSiloResult.Failure(CipherSiloError.VaultError.FolderNotFound(folderId))

    suspend fun summarizeFolderDeletion(folderId: String): CipherSiloResult<FolderDeletionSummary>

    suspend fun deleteFolder(folderId: String): CipherSiloResult<Unit>

    suspend fun moveFiles(fileIds: List<String>, targetFolderId: String): CipherSiloResult<Unit>

    suspend fun moveFilesWithUndo(
        fileIds: List<String>,
        targetFolderId: String
    ): CipherSiloResult<MoveUndoToken> = when (val res = moveFiles(fileIds, targetFolderId)) {
        is CipherSiloResult.Success -> CipherSiloResult.Success(MoveUndoToken(emptyMap()))
        is CipherSiloResult.Failure -> res
    }

    suspend fun undoMoveFiles(token: MoveUndoToken): CipherSiloResult<Unit> {
        val grouped = token.previousFolderByFileId.entries.groupBy({ it.value }, { it.key })
        for ((folderId, fileIds) in grouped) {
            when (val res = moveFiles(fileIds, folderId)) {
                is CipherSiloResult.Success -> Unit
                is CipherSiloResult.Failure -> return res
            }
        }
        return CipherSiloResult.Success(Unit)
    }

    /** Explicit user-initiated deletion from the Vault tab only (local deletes never call this). */
    suspend fun deleteFiles(fileIds: List<String>): CipherSiloResult<Unit>

    suspend fun upsertBackupRule(rule: BackupRule): CipherSiloResult<Unit>

    suspend fun deleteBackupRule(ruleId: String): CipherSiloResult<Unit>

    suspend fun enqueueManualUploads(
        localUris: List<String>,
        targetFolderId: String
    ): CipherSiloResult<List<TransferTask>>

    suspend fun enqueueDownloads(fileIds: List<String>): CipherSiloResult<List<TransferTask>>

    suspend fun enqueueDownloadsWithLocalCheck(fileIds: List<String>): CipherSiloResult<EnqueueDownloadOutcome> =
        when (val res = enqueueDownloads(fileIds)) {
            is CipherSiloResult.Success -> CipherSiloResult.Success(EnqueueDownloadOutcome(res.value, 0))
            is CipherSiloResult.Failure -> res
        }

    suspend fun pauseTransfer(taskId: String): CipherSiloResult<Unit>

    suspend fun resumeTransfer(taskId: String): CipherSiloResult<Unit> = CipherSiloResult.Success(Unit)

    suspend fun cancelTransfer(taskId: String): CipherSiloResult<Unit>

    suspend fun triggerSyncNow(): CipherSiloResult<Unit>

    suspend fun triggerSyncNow(ignoreConstraints: Boolean): CipherSiloResult<Unit> = triggerSyncNow()

    suspend fun refreshConnectedDevices(): CipherSiloResult<Unit> = CipherSiloResult.Success(Unit)

    suspend fun removeConnectedDevice(deviceId: String): CipherSiloResult<Unit> = CipherSiloResult.Success(Unit)

    suspend fun pauseSync(): CipherSiloResult<Unit> = CipherSiloResult.Success(Unit)

    suspend fun rebuildLocalIndexFromBucket(): CipherSiloResult<Unit>

    suspend fun refreshVaultFromBucket(): CipherSiloResult<Unit> = CipherSiloResult.Success(Unit)

    suspend fun reconcileLocalMedia(
        onProgress: (matched: Int, totalCloudOnly: Int) -> Unit = { _, _ -> }
    ): CipherSiloResult<LocalReconciliationSummary> =
        CipherSiloResult.Success(LocalReconciliationSummary(0, 0, 0))
}
