package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.database.EncryptedPreferenceStore
import com.calebms.ciphersilo.core.database.VaultLocalStore
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.CryptoEngine
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.EncryptedVideoStreamSession
import com.calebms.ciphersilo.core.model.EnqueueDownloadOutcome
import com.calebms.ciphersilo.core.model.FolderDeletionSummary
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.LocalReconciliationSummary
import com.calebms.ciphersilo.core.model.MasterKey
import com.calebms.ciphersilo.core.model.MoveUndoToken
import com.calebms.ciphersilo.core.model.StorageProvider
import com.calebms.ciphersilo.core.model.SyncState
import com.calebms.ciphersilo.core.model.TransferDirection
import com.calebms.ciphersilo.core.model.TransferStatus
import com.calebms.ciphersilo.core.model.TransferTask
import com.calebms.ciphersilo.core.model.UsageSummary
import com.calebms.ciphersilo.core.model.UsageTimeframe
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import com.calebms.ciphersilo.core.model.VaultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.UUID

data class ThumbnailBackfillReport(
    val scanned: Int,
    val generated: Int,
    val failed: Int
)

/**
 * Complete production implementation of [VaultRepository] backing the Dashboard, Vault Browser,
 * Backup Rules, and Settings/Repair screens.
 *
 * Security & correctness invariants:
 * - Folder rename and file move are strictly O(1) metadata edits (ZERO blob re-uploads).
 * - Deleting a folder tombstones descendants and deletes ONLY unreferenced blobs & thumbnails.
 * - `Main` root folder can NEVER be deleted.
 * - Passphrase rotation re-wraps MK in `vault.json` only (ZERO blob re-encryption).
 */
class DefaultVaultRepository(
    private val storage: StorageProvider,
    private val crypto: CryptoEngine,
    private val localStore: VaultLocalStore,
    private val secretStore: EncryptedPreferenceStore,
    private val localDeviceId: String,
    private val backupPipeline: BackupPipelineEngine,
    private val masterKeyProvider: () -> MasterKey?,
    private val thumbnailGenerator: ThumbnailGenerator = ThumbnailGenerator { _, _, _ -> null },
    private val reconciliationEngine: LocalReconciliationEngine? = null,
    private val downloadPipeline: DownloadPipelineEngine? = null,
    private val onDownloadQueueChanged: () -> Unit = {},
    private val clockEpochMs: () -> Long = System::currentTimeMillis,
    private val onPauseSyncRequested: () -> Unit = {},
    private val runManualBackupCycle: (suspend (suspend (suspend (UploadProgressUpdate) -> Unit) -> CipherSiloResult<BackupCycleReport>) -> CipherSiloResult<BackupCycleReport>)? = null,
    private val manualSyncScope: CoroutineScope? = null
) : VaultRepository {

    @Volatile
    private var activeManualSyncDeferred: Deferred<CipherSiloResult<Unit>>? = null

    fun cancelActiveManualSync() {
        activeManualSyncDeferred?.cancel()
        activeManualSyncDeferred = null
    }

    private val journalEngine = JournalSyncEngine(
        storage = storage,
        crypto = crypto,
        localStore = localStore,
        localDeviceId = localDeviceId,
        clockEpochMs = clockEpochMs
    )

    override fun observeSyncState(): Flow<SyncState> = backupPipeline.syncState

    override fun observeFolders(parentId: String?): Flow<List<VaultFolder>> =
        localStore.observeActiveFolders(parentId)

    override fun observeAllFolders(): Flow<List<VaultFolder>> =
        localStore.observeAllActiveFolders()

    override fun observeFiles(folderId: String): Flow<List<VaultFile>> =
        localStore.observeActiveFiles(folderId)

    override fun observeAllFiles(): Flow<List<VaultFile>> =
        localStore.observeAllActiveFiles()

    override fun observeBackupRules(): Flow<List<BackupRule>> =
        localStore.observeBackupRules()

    override fun observeTransferQueue(): Flow<List<TransferTask>> =
        localStore.observeTransferQueue()

    override fun observeUsageSummary(timeframe: UsageTimeframe): Flow<UsageSummary> =
        localStore.observeUsageSummary(timeframe, clockEpochMs())

    override fun observeConnectedDevices(): Flow<List<DeviceProfile>> =
        localStore.observeDeviceProfiles()

    override suspend fun getMainRootFolder(): CipherSiloResult<VaultFolder> =
        localStore.getMainRootFolder()?.let { CipherSiloResult.Success(it) }
            ?: CipherSiloResult.Failure(CipherSiloError.VaultError.FolderNotFound(VaultBootstrapper.MAIN_ROOT_FOLDER_ID))

    override suspend fun createFolder(parentId: String, name: String): CipherSiloResult<VaultFolder> {
        val mk = requireMasterKey() ?: return CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            return CipherSiloResult.Failure(CipherSiloError.VaultError.FolderNotFound("Folder name cannot be blank"))
        }
        val parent = localStore.getFolderById(parentId)
        if (parent == null || parent.isDeleted) {
            return CipherSiloResult.Failure(CipherSiloError.VaultError.FolderNotFound(parentId))
        }
        val now = clockEpochMs()
        val folder = VaultFolder(
            folderId = UUID.randomUUID().toString(),
            parentId = parentId,
            name = trimmed,
            isMainRoot = false,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
            isDeleted = false,
            modifiedByDeviceId = localDeviceId
        )
        journalEngine.recordLocalFolderMutation(folder)
        return when (val flush = journalEngine.flushPendingJournal(mk)) {
            is CipherSiloResult.Success -> CipherSiloResult.Success(folder)
            is CipherSiloResult.Failure -> flush
        }
    }

    override suspend fun renameFolder(folderId: String, newName: String): CipherSiloResult<VaultFolder> {
        val mk = requireMasterKey() ?: return CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) {
            return CipherSiloResult.Failure(CipherSiloError.VaultError.FolderNotFound("Folder name cannot be blank"))
        }
        val existing = localStore.getFolderById(folderId)
        if (existing == null || existing.isDeleted) {
            return CipherSiloResult.Failure(CipherSiloError.VaultError.FolderNotFound(folderId))
        }
        val updated = existing.copy(
            name = trimmed,
            updatedAtEpochMs = clockEpochMs(),
            modifiedByDeviceId = localDeviceId
        )
        // Strictly O(1) metadata edit — zero blob re-uploads!
        journalEngine.recordLocalFolderMutation(updated)
        return when (val flush = journalEngine.flushPendingJournal(mk)) {
            is CipherSiloResult.Success -> CipherSiloResult.Success(updated)
            is CipherSiloResult.Failure -> flush
        }
    }

    override suspend fun moveFolder(folderId: String, newParentId: String): CipherSiloResult<VaultFolder> {
        val folder = localStore.getFolderById(folderId)
        if (folder == null || folder.isDeleted) {
            return CipherSiloResult.Failure(CipherSiloError.VaultError.FolderNotFound(folderId))
        }
        if (folder.isMainRoot) {
            return CipherSiloResult.Failure(CipherSiloError.VaultError.CannotMoveMainRoot)
        }
        val newParent = localStore.getFolderById(newParentId)
        if (newParent == null || newParent.isDeleted) {
            return CipherSiloResult.Failure(CipherSiloError.VaultError.FolderNotFound(newParentId))
        }
        if (newParentId == folderId) {
            return CipherSiloResult.Failure(CipherSiloError.VaultError.InvalidFolderMoveCycle)
        }
        // Cycle guard: walk upward from newParent to root and reject if folderId is an ancestor.
        val visited = mutableSetOf(newParentId)
        var ancestorId = newParent.parentId
        while (ancestorId != null) {
            if (ancestorId == folderId) {
                return CipherSiloResult.Failure(CipherSiloError.VaultError.InvalidFolderMoveCycle)
            }
            if (!visited.add(ancestorId)) break
            ancestorId = localStore.getFolderById(ancestorId)?.parentId
        }
        if (folder.parentId == newParentId) {
            return CipherSiloResult.Success(folder)
        }
        val updated = localStore.runInTransaction {
            val nextUpdatedAt = maxOf(clockEpochMs(), folder.updatedAtEpochMs + 1L)
            val moved = folder.copy(
                parentId = newParentId,
                updatedAtEpochMs = nextUpdatedAt,
                modifiedByDeviceId = localDeviceId
            )
            // Strictly O(1) metadata edit — zero blob re-uploads!
            journalEngine.recordLocalFolderMutation(moved)
            moved
        }
        bestEffortFlushJournal()
        return CipherSiloResult.Success(updated)
    }

    override suspend fun summarizeFolderDeletion(folderId: String): CipherSiloResult<FolderDeletionSummary> {
        val target = localStore.getFolderById(folderId)
            ?: return CipherSiloResult.Failure(CipherSiloError.VaultError.FolderNotFound(folderId))
        if (target.isDeleted) {
            return CipherSiloResult.Failure(CipherSiloError.VaultError.FolderNotFound(folderId))
        }
        if (target.isMainRoot) {
            return CipherSiloResult.Failure(CipherSiloError.VaultError.CannotDeleteMainRoot)
        }

        val (descendantFolders, descendantFiles) = collectSubtree(folderId)
        return CipherSiloResult.Success(
            FolderDeletionSummary(
                folderId = target.folderId,
                folderName = target.name,
                nestedFolderCount = descendantFolders.size - 1,
                fileCount = descendantFiles.size,
                totalPlainSizeBytes = descendantFiles.sumOf { it.plainSizeBytes }
            )
        )
    }

    override suspend fun deleteFolder(folderId: String): CipherSiloResult<Unit> = withContext(Dispatchers.IO) {
        val mk = requireMasterKey() ?: return@withContext CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
        val target = localStore.getFolderById(folderId)
            ?: return@withContext CipherSiloResult.Failure(CipherSiloError.VaultError.FolderNotFound(folderId))
        if (target.isMainRoot) {
            return@withContext CipherSiloResult.Failure(CipherSiloError.VaultError.CannotDeleteMainRoot)
        }

        val (subtreeFolders, subtreeFiles) = collectSubtree(folderId)
        val now = clockEpochMs()
        val candidateBlobIds = subtreeFiles.map { it.blobId }.toSet()

        for (file in subtreeFiles) {
            journalEngine.recordLocalFileMutation(file.copy(isDeleted = true, updatedAtEpochMs = now))
        }
        for (folder in subtreeFolders) {
            journalEngine.recordLocalFolderMutation(
                folder.copy(isDeleted = true, updatedAtEpochMs = now, modifiedByDeviceId = localDeviceId)
            )
        }

        when (val flush = journalEngine.flushPendingJournal(mk)) {
            is CipherSiloResult.Success -> Unit
            is CipherSiloResult.Failure -> return@withContext flush
        }

        deleteUnreferencedBlobs(candidateBlobIds)
    }

    override suspend fun moveFiles(fileIds: List<String>, targetFolderId: String): CipherSiloResult<Unit> =
        when (val res = moveFilesWithUndo(fileIds, targetFolderId)) {
            is CipherSiloResult.Success -> CipherSiloResult.Success(Unit)
            is CipherSiloResult.Failure -> res
        }

    override suspend fun moveFilesWithUndo(
        fileIds: List<String>,
        targetFolderId: String
    ): CipherSiloResult<MoveUndoToken> {
        val target = localStore.getFolderById(targetFolderId)
        if (target == null || target.isDeleted) {
            return CipherSiloResult.Failure(CipherSiloError.VaultError.FolderNotFound(targetFolderId))
        }
        val previousFolderByFileId = linkedMapOf<String, String>()
        localStore.runInTransaction {
            val now = clockEpochMs()
            for (fileId in fileIds.distinct()) {
                val rec = localStore.getFileRecordById(fileId) ?: continue
                if (rec.file.isDeleted || rec.file.folderId == targetFolderId) continue
                previousFolderByFileId[fileId] = rec.file.folderId
                val nextUpdatedAt = maxOf(now, rec.file.updatedAtEpochMs + 1L)
                journalEngine.recordLocalFileMutation(
                    rec.file.copy(folderId = targetFolderId, updatedAtEpochMs = nextUpdatedAt)
                )
            }
        }
        if (previousFolderByFileId.isNotEmpty()) {
            bestEffortFlushJournal()
        }
        return CipherSiloResult.Success(MoveUndoToken(previousFolderByFileId.toMap()))
    }

    override suspend fun undoMoveFiles(token: MoveUndoToken): CipherSiloResult<Unit> {
        if (token.previousFolderByFileId.isEmpty()) {
            return CipherSiloResult.Success(Unit)
        }
        var restoredAny = false
        localStore.runInTransaction {
            val now = clockEpochMs()
            for ((fileId, prevFolderId) in token.previousFolderByFileId) {
                val prevFolder = localStore.getFolderById(prevFolderId) ?: continue
                if (prevFolder.isDeleted) continue
                val rec = localStore.getFileRecordById(fileId) ?: continue
                if (rec.file.isDeleted || rec.file.folderId == prevFolderId) continue
                val nextUpdatedAt = maxOf(now, rec.file.updatedAtEpochMs + 1L)
                journalEngine.recordLocalFileMutation(
                    rec.file.copy(folderId = prevFolderId, updatedAtEpochMs = nextUpdatedAt)
                )
                restoredAny = true
            }
        }
        if (restoredAny) {
            bestEffortFlushJournal()
        }
        return CipherSiloResult.Success(Unit)
    }

    override suspend fun deleteFiles(fileIds: List<String>): CipherSiloResult<Unit> = withContext(Dispatchers.IO) {
        val mk = requireMasterKey() ?: return@withContext CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
        val now = clockEpochMs()
        val candidateBlobIds = mutableSetOf<String>()
        for (fileId in fileIds) {
            val rec = localStore.getFileRecordById(fileId) ?: continue
            if (rec.file.isDeleted) continue
            candidateBlobIds.add(rec.file.blobId)
            journalEngine.recordLocalFileMutation(rec.file.copy(isDeleted = true, updatedAtEpochMs = now))
        }
        when (val flush = journalEngine.flushPendingJournal(mk)) {
            is CipherSiloResult.Success -> Unit
            is CipherSiloResult.Failure -> return@withContext flush
        }
        deleteUnreferencedBlobs(candidateBlobIds)
    }

    /** Opens a zero-disk random-access encrypted video stream reader for [file]. */
    fun openVideoStream(file: VaultFile): CipherSiloResult<EncryptedVideoStreamSession> {
        val mk = requireMasterKey() ?: return CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
        val dek = when (val unwrapped = crypto.unwrapFileDek(mk, file.fileId, file.blobId, file.encryptedDekBase64)) {
            is CipherSiloResult.Success -> unwrapped.value
            is CipherSiloResult.Failure -> return unwrapped
        }
        return CipherSiloResult.Success(
            EncryptedBlobChunkReader(
                fileId = file.fileId,
                blobId = file.blobId,
                plainSizeBytes = file.plainSizeBytes,
                encryptedSizeBytes = file.encryptedSizeBytes,
                fileDek = dek,
                storage = storage,
                crypto = crypto
            )
        )
    }

    /** Manually generates and uploads encrypted `thumbs/` for local photos/videos missing one. */
    suspend fun backfillMissingThumbnails(
        onProgress: (processed: Int, total: Int, generated: Int) -> Unit = { _, _, _ -> }
    ): CipherSiloResult<ThumbnailBackfillReport> = withContext(Dispatchers.IO) {
        val mk = requireMasterKey() ?: return@withContext CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
        val candidates = localStore.getAllFileRecordsIncludingDeleted()
            .map { it.file }
            .filter { file ->
                !file.isDeleted &&
                    !file.hasThumbnail &&
                    file.localPresenceState == LocalPresenceState.LOCAL_AND_BACKED_UP &&
                    !file.localUri.isNullOrBlank() &&
                    AndroidThumbnailGenerator.isThumbnailableMedia(file.mimeType, file.displayName)
            }

        var processed = 0
        var generated = 0
        var failed = 0
        var sinceFlush = 0
        val total = candidates.size
        onProgress(0, total, 0)

        try {
            for (file in candidates) {
                if (!currentCoroutineContext().isActive) throw CancellationException("Thumbnail backfill cancelled")
                val localUri = file.localUri ?: continue
                var uploadedSize: Long? = null
                try {
                    val webp = thumbnailGenerator.generateWebpThumbnail(localUri, file.mimeType, file.displayName)
                    if (webp != null && webp.isNotEmpty()) {
                        val dek = when (
                            val unwrapped = crypto.unwrapFileDek(mk, file.fileId, file.blobId, file.encryptedDekBase64)
                        ) {
                            is CipherSiloResult.Success -> unwrapped.value
                            is CipherSiloResult.Failure -> null
                        }
                        if (dek != null) {
                            dek.use { fileDek ->
                                val enc = crypto.encryptThumbnail(file.blobId, fileDek, webp)
                                if (enc is CipherSiloResult.Success) {
                                    val thumbKey = CryptoConstants.thumbObjectKey(file.blobId)
                                    val put = storage.putObject(
                                        key = thumbKey,
                                        contentLength = enc.value.size.toLong(),
                                        contentType = "application/octet-stream"
                                    ) { ByteArrayInputStream(enc.value) }
                                    if (put is CipherSiloResult.Success) {
                                        uploadedSize = enc.value.size.toLong()
                                    }
                                }
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    uploadedSize = null
                }

                if (uploadedSize != null) {
                    val nextUpdatedAt = maxOf(clockEpochMs(), file.updatedAtEpochMs + 1L)
                    journalEngine.recordLocalFileMutation(
                        file.copy(
                            updatedAtEpochMs = nextUpdatedAt,
                            hasThumbnail = true,
                            thumbEncryptedSizeBytes = uploadedSize
                        )
                    )
                    generated++
                    sinceFlush++
                    if (sinceFlush >= 20) {
                        journalEngine.flushPendingJournal(mk)
                        sinceFlush = 0
                    }
                } else {
                    failed++
                }
                processed++
                onProgress(processed, total, generated)
            }
        } finally {
            if (sinceFlush > 0) {
                runCatching { journalEngine.flushPendingJournal(mk) }
            }
        }

        CipherSiloResult.Success(
            ThumbnailBackfillReport(
                scanned = total,
                generated = generated,
                failed = failed
            )
        )
    }

    suspend fun reconcileStaleTransfers(markAsPaused: Boolean = false) {
        backupPipeline.reconcileStaleRunningTasks(markAsPaused = markAsPaused)
    }

    /** Streams and decrypts a cloud blob directly into [destination] without buffering whole files in RAM. */
    suspend fun downloadAndDecryptFile(
        fileId: String,
        destination: OutputStream,
        onBytesDecrypted: (Long) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): CipherSiloResult<Long> = withContext(Dispatchers.IO) {
        val mk = requireMasterKey() ?: return@withContext CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
        val file = localStore.getFileRecordById(fileId)?.file
            ?: return@withContext CipherSiloResult.Failure(CipherSiloError.VaultError.FileNotFound(fileId))
        if (file.isDeleted) {
            return@withContext CipherSiloResult.Failure(CipherSiloError.VaultError.FileNotFound(fileId))
        }

        val dek = when (val unwrapped = crypto.unwrapFileDek(mk, file.fileId, file.blobId, file.encryptedDekBase64)) {
            is CipherSiloResult.Success -> unwrapped.value
            is CipherSiloResult.Failure -> return@withContext unwrapped
        }
        dek.use { fileDek ->
            val stream = when (val get = storage.getObject(CryptoConstants.blobObjectKey(file.blobId))) {
                is CipherSiloResult.Success -> get.value
                is CipherSiloResult.Failure -> return@use get
            }
            val countingOut = ProgressCancelableOutputStream(destination, onBytesDecrypted, isCancelled)
            stream.use { input ->
                try {
                    crypto.decryptBlobStream(file.blobId, fileDek, input, countingOut)
                } catch (ce: CancellationException) {
                    throw ce
                }
            }
        }
    }

    /** Rotates vault passphrase by re-wrapping MK in `vault.json` only (zero blob re-encryption). */
    suspend fun rotatePassphrase(newPassphrase: CharArray): CipherSiloResult<Unit> = withContext(Dispatchers.IO) {
        val mk = requireMasterKey() ?: return@withContext CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
        val existingJson = when (val get = storage.getObject(CryptoConstants.VAULT_METADATA_KEY)) {
            is CipherSiloResult.Success -> get.value.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            is CipherSiloResult.Failure -> return@withContext get
        }
        val rotatedJson = when (
            val rot = withContext(Dispatchers.Default) {
                crypto.rotatePassphrase(existingJson, mk, newPassphrase)
            }
        ) {
            is CipherSiloResult.Success -> rot.value
            is CipherSiloResult.Failure -> return@withContext rot
        }
        val bytes = rotatedJson.toByteArray(StandardCharsets.UTF_8)
        when (val put = storage.putObject(
            key = CryptoConstants.VAULT_METADATA_KEY,
            contentLength = bytes.size.toLong(),
            contentType = "application/json"
        ) { ByteArrayInputStream(bytes) }) {
            is CipherSiloResult.Success -> CipherSiloResult.Success(Unit)
            is CipherSiloResult.Failure -> put
        }
    }

    override suspend fun upsertBackupRule(rule: BackupRule): CipherSiloResult<Unit> {
        localStore.upsertBackupRule(rule)
        return CipherSiloResult.Success(Unit)
    }

    override suspend fun deleteBackupRule(ruleId: String): CipherSiloResult<Unit> {
        localStore.deleteBackupRule(ruleId)
        return CipherSiloResult.Success(Unit)
    }

    override suspend fun enqueueManualUploads(
        localUris: List<String>,
        targetFolderId: String
    ): CipherSiloResult<List<TransferTask>> = withContext(Dispatchers.IO) {
        val mk = requireMasterKey()
            ?: return@withContext CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
        val tasks = mutableListOf<TransferTask>()
        var lastError: CipherSiloError? = null
        for (uri in localUris) {
            when (val prepared = backupPipeline.prepareManualUploadTask(mk, uri, targetFolderId)) {
                is CipherSiloResult.Success -> prepared.value?.let { tasks.add(it) }
                is CipherSiloResult.Failure -> lastError = prepared.error
            }
        }
        if (tasks.isEmpty() && lastError != null) {
            CipherSiloResult.Failure(lastError)
        } else {
            CipherSiloResult.Success(tasks)
        }
    }

    override suspend fun enqueueDownloads(fileIds: List<String>): CipherSiloResult<List<TransferTask>> =
        when (val outcome = enqueueDownloadsWithLocalCheck(fileIds)) {
            is CipherSiloResult.Success -> CipherSiloResult.Success(outcome.value.queuedTasks)
            is CipherSiloResult.Failure -> outcome
        }

    override suspend fun enqueueDownloadsWithLocalCheck(
        fileIds: List<String>
    ): CipherSiloResult<EnqueueDownloadOutcome> {
        val now = clockEpochMs()
        val queuedTasks = mutableListOf<TransferTask>()
        var alreadyLocalCount = 0

        for (fileId in fileIds.distinct()) {
            val file = localStore.getFileRecordById(fileId)?.file ?: continue
            if (file.isDeleted) continue

            // Pre-download local check: skip wasting egress if exact size+hash copy is already on phone.
            if (file.localPresenceState == LocalPresenceState.CLOUD_ONLY && reconciliationEngine != null) {
                val matchedUri = reconciliationEngine.findLocalMatchForSingleFile(file)
                if (matchedUri != null) {
                    alreadyLocalCount++
                    continue
                }
            } else if (file.localPresenceState == LocalPresenceState.LOCAL_AND_BACKED_UP && !file.localUri.isNullOrBlank()) {
                alreadyLocalCount++
                continue
            }

            // Avoid duplicating an existing download task for this file.
            val existing = downloadPipeline?.findExistingDownloadTask(fileId)
            if (existing != null) {
                if (existing.status == TransferStatus.PAUSED || existing.status == TransferStatus.FAILED) {
                    val requeued = existing.copy(
                        status = TransferStatus.QUEUED,
                        bytesTransferred = 0L,
                        lastError = null
                    )
                    localStore.upsertTransferTask(requeued)
                    queuedTasks.add(requeued)
                } else {
                    queuedTasks.add(existing)
                }
                continue
            }

            val task = TransferTask(
                taskId = UUID.randomUUID().toString(),
                direction = TransferDirection.DOWNLOAD,
                fileId = fileId,
                localUri = "",
                targetFolderId = file.folderId,
                status = TransferStatus.QUEUED,
                bytesTransferred = 0L,
                totalBytes = file.plainSizeBytes,
                retryCount = 0,
                createdAtEpochMs = now,
                displayName = file.displayName,
                mimeType = file.mimeType
            )
            localStore.upsertTransferTask(task)
            queuedTasks.add(task)
        }

        if (queuedTasks.isNotEmpty()) {
            onDownloadQueueChanged()
        }
        return CipherSiloResult.Success(
            EnqueueDownloadOutcome(
                queuedTasks = queuedTasks,
                alreadyLocalCount = alreadyLocalCount
            )
        )
    }

    override suspend fun pauseTransfer(taskId: String): CipherSiloResult<Unit> {
        val task = localStore.getTransferTask(taskId) ?: return CipherSiloResult.Success(Unit)
        if (task.direction == TransferDirection.DOWNLOAD && downloadPipeline != null) {
            downloadPipeline.pauseDownload(taskId)
        } else {
            localStore.upsertTransferTask(task.copy(status = TransferStatus.PAUSED))
        }
        return CipherSiloResult.Success(Unit)
    }

    override suspend fun resumeTransfer(taskId: String): CipherSiloResult<Unit> {
        val task = localStore.getTransferTask(taskId) ?: return CipherSiloResult.Success(Unit)
        if (task.direction == TransferDirection.DOWNLOAD && downloadPipeline != null) {
            downloadPipeline.resumeDownload(taskId)
            onDownloadQueueChanged()
        } else {
            localStore.upsertTransferTask(task.copy(status = TransferStatus.QUEUED, lastError = null))
        }
        return CipherSiloResult.Success(Unit)
    }

    override suspend fun cancelTransfer(taskId: String): CipherSiloResult<Unit> {
        val task = localStore.getTransferTask(taskId) ?: return CipherSiloResult.Success(Unit)
        if (task.direction == TransferDirection.DOWNLOAD && downloadPipeline != null) {
            downloadPipeline.cancelDownload(taskId)
        } else {
            localStore.upsertTransferTask(task.copy(status = TransferStatus.CANCELLED))
        }
        return CipherSiloResult.Success(Unit)
    }

    override suspend fun triggerSyncNow(): CipherSiloResult<Unit> =
        triggerSyncNow(ignoreConstraints = false)

    override suspend fun triggerSyncNow(ignoreConstraints: Boolean): CipherSiloResult<Unit> {
        val mk = requireMasterKey() ?: return CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
        val prefs = secretStore.loadSyncPreferences()
        backupPipeline.checkPreflightConstraints(prefs, ignoreConstraints)?.let { err ->
            return CipherSiloResult.Failure(err)
        }
        val executeCycle: suspend () -> CipherSiloResult<Unit> = {
            val result = if (runManualBackupCycle != null) {
                runManualBackupCycle { onProgress ->
                    backupPipeline.runBackupCycle(
                        masterKey = mk,
                        preferences = prefs,
                        onProgress = onProgress,
                        ignoreConstraints = ignoreConstraints,
                        isManualTrigger = true
                    )
                }
            } else {
                backupPipeline.runBackupCycle(
                    masterKey = mk,
                    preferences = prefs,
                    ignoreConstraints = ignoreConstraints,
                    isManualTrigger = true
                )
            }
            when (result) {
                is CipherSiloResult.Success -> CipherSiloResult.Success(Unit)
                is CipherSiloResult.Failure -> result
            }
        }
        val scope = manualSyncScope ?: return executeCycle()
        val deferred = synchronized(this) {
            val existing = activeManualSyncDeferred
            if (existing != null && existing.isActive) {
                existing
            } else {
                scope.async {
                    try {
                        executeCycle()
                    } finally {
                        synchronized(this@DefaultVaultRepository) {
                            activeManualSyncDeferred = null
                        }
                    }
                }.also { activeManualSyncDeferred = it }
            }
        }
        // If caller (tab composition) is cancelled, only await() cancels; app-scoped sync keeps running!
        return deferred.await()
    }

    override suspend fun refreshConnectedDevices(): CipherSiloResult<Unit> = withContext(Dispatchers.IO) {
        val mk = requireMasterKey() ?: return@withContext CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
        when (val pulled = journalEngine.pullDeviceProfiles(mk)) {
            is CipherSiloResult.Success -> CipherSiloResult.Success(Unit)
            is CipherSiloResult.Failure -> pulled
        }
    }

    override suspend fun removeConnectedDevice(deviceId: String): CipherSiloResult<Unit> =
        journalEngine.removeDeviceProfile(deviceId)

    override suspend fun pauseSync(): CipherSiloResult<Unit> {
        onPauseSyncRequested()
        backupPipeline.requestPause()
        backupPipeline.reconcileStaleRunningTasks(markAsPaused = true)
        return CipherSiloResult.Success(Unit)
    }

    override suspend fun rebuildLocalIndexFromBucket(): CipherSiloResult<Unit> = withContext(Dispatchers.IO) {
        val mk = requireMasterKey() ?: return@withContext CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
        when (val res = journalEngine.rebuildLocalIndexFromBucket(mk)) {
            is CipherSiloResult.Success -> {
                runCatching { journalEngine.pullDeviceProfiles(mk) }
                CipherSiloResult.Success(Unit)
            }
            is CipherSiloResult.Failure -> res
        }
    }

    override suspend fun refreshVaultFromBucket(): CipherSiloResult<Unit> = withContext(Dispatchers.IO) {
        val mk = requireMasterKey() ?: return@withContext CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
        when (val pulled = journalEngine.pullRemoteChanges(mk)) {
            is CipherSiloResult.Success -> {
                runCatching { journalEngine.pullDeviceProfiles(mk) }
                reconcileLocalMedia()
                CipherSiloResult.Success(Unit)
            }
            is CipherSiloResult.Failure -> pulled
        }
    }

    override suspend fun reconcileLocalMedia(
        onProgress: (matched: Int, totalCloudOnly: Int) -> Unit
    ): CipherSiloResult<LocalReconciliationSummary> = withContext(Dispatchers.IO) {
        if (reconciliationEngine != null) {
            CipherSiloResult.Success(reconciliationEngine.reconcile(onProgress))
        } else {
            val changed = backupPipeline.reconcileLocalPresence()
            CipherSiloResult.Success(LocalReconciliationSummary(0, changed, 0))
        }
    }

    private suspend fun collectSubtree(rootFolderId: String): Pair<List<VaultFolder>, List<VaultFile>> {
        val allFolders = localStore.getAllFoldersIncludingDeleted().filter { !it.isDeleted }
        val allFiles = localStore.getAllFileRecordsIncludingDeleted().map { it.file }.filter { !it.isDeleted }
        val childrenByParent = allFolders.groupBy { it.parentId }

        val collectedFolders = mutableListOf<VaultFolder>()
        val queue = ArrayDeque<String>()
        queue.add(rootFolderId)
        val folderById = allFolders.associateBy { it.folderId }

        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            val folder = folderById[id] ?: continue
            collectedFolders.add(folder)
            childrenByParent[id].orEmpty().forEach { child -> queue.add(child.folderId) }
        }

        val folderIdSet = collectedFolders.map { it.folderId }.toSet()
        val collectedFiles = allFiles.filter { it.folderId in folderIdSet }
        return collectedFolders to collectedFiles
    }

    private suspend fun deleteUnreferencedBlobs(candidateBlobIds: Set<String>): CipherSiloResult<Unit> {
        val keysToDelete = mutableListOf<String>()
        for (blobId in candidateBlobIds) {
            if (localStore.countActiveReferencesToBlob(blobId) == 0) {
                keysToDelete.add(CryptoConstants.blobObjectKey(blobId))
                keysToDelete.add(CryptoConstants.thumbObjectKey(blobId))
            }
        }
        if (keysToDelete.isEmpty()) return CipherSiloResult.Success(Unit)
        return when (val del = storage.deleteObjects(keysToDelete)) {
            is CipherSiloResult.Success -> CipherSiloResult.Success(Unit)
            is CipherSiloResult.Failure -> del
        }
    }

    private suspend fun bestEffortFlushJournal() = withContext(Dispatchers.IO) {
        val mk = masterKeyProvider() ?: return@withContext
        runCatching { journalEngine.flushPendingJournal(mk) }
    }

    private fun requireMasterKey(): MasterKey? = masterKeyProvider()
}

private class ProgressCancelableOutputStream(
    private val delegate: OutputStream,
    private val onBytesWritten: (Long) -> Unit,
    private val isCancelled: () -> Boolean
) : OutputStream() {
    private var totalWritten = 0L
    private var lastReportedBytes = 0L
    private var lastReportedAtMs = 0L

    override fun write(b: Int) {
        checkCancelled()
        delegate.write(b)
        totalWritten += 1L
        reportIfDue(force = false)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        checkCancelled()
        delegate.write(b, off, len)
        totalWritten += len.toLong()
        reportIfDue(force = false)
    }

    override fun flush() {
        delegate.flush()
        reportIfDue(force = true)
    }

    private fun checkCancelled() {
        if (isCancelled()) {
            throw CancellationException("Preview decryption cancelled")
        }
    }

    private fun reportIfDue(force: Boolean) {
        val now = System.currentTimeMillis()
        if (force || (totalWritten - lastReportedBytes) >= 65_536L || (now - lastReportedAtMs) >= 50L) {
            lastReportedBytes = totalWritten
            lastReportedAtMs = now
            onBytesWritten(totalWritten)
        }
    }
}
