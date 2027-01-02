package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.database.VaultLocalStore
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.CryptoEngine
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.MasterKey
import com.calebms.ciphersilo.core.model.StorageProvider
import com.calebms.ciphersilo.core.model.SyncPreferences
import com.calebms.ciphersilo.core.model.SyncState
import com.calebms.ciphersilo.core.model.TransferDirection
import com.calebms.ciphersilo.core.model.TransferStatus
import com.calebms.ciphersilo.core.model.TransferTask
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.storage.MultipartCheckpoint
import com.calebms.ciphersilo.core.storage.MultipartCheckpointListener
import com.calebms.ciphersilo.core.storage.ResumableMultipartUploader
import com.calebms.ciphersilo.core.storage.isTransientRetryable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.apache.commons.codec.digest.Blake3
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.UUID

@Serializable
data class UploadCheckpointDto(
    val blobId: String,
    val encryptedDekBase64: String,
    val encryptedSizeBytes: Long,
    val contentHashHex: String,
    val displayName: String,
    val mimeType: String,
    val plainSizeBytes: Long,
    val originalCreatedAtEpochMs: Long,
    val uploadId: String? = null,
    val completedParts: Map<Int, String> = emptyMap()
)

data class UploadProgressUpdate(
    val phase: String,
    val itemIndex: Int = 0,
    val totalItems: Int = 0,
    val displayName: String = "",
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val indeterminate: Boolean = false
)

data class BackupCycleReport(
    val reconciledMissingLocal: Int,
    val deduplicatedCount: Int,
    val uploadedCount: Int,
    val flushedJournalSeq: Long?,
    val createdSnapshotKey: String?,
    val failedCount: Int = 0,
    val wasPaused: Boolean = false,
    val hasTransientFailure: Boolean = false
)

private data class ScanRulesOutcome(
    val deduplicatedCount: Int,
    val pendingRuleCursors: Map<String, Pair<com.calebms.ciphersilo.core.model.BackupRule, Long>>
)

fun interface PreflightConstraintChecker {
    /** Returns a [CipherSiloError] if network/charging/disk constraints block syncing, or `null` to proceed. */
    fun check(prefs: SyncPreferences): CipherSiloError?
}

/**
 * Orchestrates Flow D (Background Auto-Backup Engine):
 * 1. Pre-flight guards (Mutex preventing parallel syncs, constraint checks).
 * 2. Pull remote snapshots/journals first.
 * 3. Reconcile local files (local deletion transitions to `CLOUD_ONLY` — NEVER deletes cloud backups!).
 * 4. Incremental rule scan + streaming BLAKE3 deduplication + enqueue into `transfer_queue`.
 * 5. Resumable streaming upload (`CSL1` + ~8 MiB multipart parts checkpointing ETags per part).
 * 6. Single batched journal flush per cycle + snapshot compaction if threshold reached.
 */
class BackupPipelineEngine(
    private val storage: StorageProvider,
    private val crypto: CryptoEngine,
    private val localStore: VaultLocalStore,
    private val mediaSource: LocalMediaSource,
    private val localDeviceId: String,
    private val deviceFriendlyName: String,
    private val appVersion: String = "0.1.0",
    private val compactionThreshold: Int = JournalSyncEngine.DEFAULT_COMPACTION_THRESHOLD,
    private val journalFlushBatchSize: Int = DEFAULT_JOURNAL_FLUSH_BATCH_SIZE,
    private val constraintChecker: PreflightConstraintChecker = PreflightConstraintChecker { null },
    private val uploader: ResumableMultipartUploader = ResumableMultipartUploader(),
    private val thumbnailGenerator: ThumbnailGenerator = ThumbnailGenerator { _, _, _ -> null },
    private val clockEpochMs: () -> Long = System::currentTimeMillis
) {
    private val syncMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val journalEngine = JournalSyncEngine(
        storage = storage,
        crypto = crypto,
        localStore = localStore,
        localDeviceId = localDeviceId,
        compactionThreshold = compactionThreshold,
        clockEpochMs = clockEpochMs
    )

    private val _syncState = MutableStateFlow(SyncState())
    val syncState: StateFlow<SyncState> = _syncState.asStateFlow()

    @Volatile
    private var pauseRequested: Boolean = false

    fun requestPause() {
        pauseRequested = true
        _syncState.update {
            it.copy(
                isSyncing = false,
                activeUploads = 0,
                statusMessage = "Paused",
                lastError = null
            )
        }
    }

    suspend fun cancelQueuedUploads(): Int {
        pauseRequested = true
        var cancelled = 0
        for (task in localStore.getPendingTransfers()) {
            if (task.direction == TransferDirection.UPLOAD &&
                (task.status == TransferStatus.QUEUED || task.status == TransferStatus.RUNNING || task.status == TransferStatus.PAUSED)
            ) {
                localStore.upsertTransferTask(task.copy(status = TransferStatus.CANCELLED, lastError = null))
                cancelled++
            }
        }
        _syncState.update {
            it.copy(
                isSyncing = false,
                activeUploads = 0,
                statusMessage = "Cancelled",
                lastError = null
            )
        }
        return cancelled
    }

    /**
     * Reconciles any transfer rows left in `RUNNING` state (e.g. after process kill, pause, or worker
     * preemption) back to `PAUSED` or `QUEUED` so the Dashboard never displays `Uploading • 0 B`
     * while idle.
     */
    suspend fun reconcileStaleRunningTasks(markAsPaused: Boolean = false): Int {
        if (!markAsPaused && syncMutex.isLocked) return 0
        val targetStatus = if (markAsPaused) TransferStatus.PAUSED else TransferStatus.QUEUED
        var reconciled = 0
        for (task in localStore.getPendingTransfers()) {
            if (task.status == TransferStatus.RUNNING) {
                localStore.upsertTransferTask(task.copy(status = targetStatus))
                reconciled++
            }
        }
        return reconciled
    }

    fun checkPreflightConstraints(
        preferences: SyncPreferences,
        ignoreConstraints: Boolean = false
    ): CipherSiloError? = if (constraintChecker is OverrideableConstraintChecker) {
        constraintChecker.check(preferences, ignoreConstraints)
    } else if (ignoreConstraints) {
        null
    } else {
        constraintChecker.check(preferences)
    }

    suspend fun runBackupCycle(
        masterKey: MasterKey,
        preferences: SyncPreferences,
        onAfterPartCheckpoint: (suspend (partNumber: Int) -> Unit)? = null,
        onProgress: (suspend (UploadProgressUpdate) -> Unit)? = null,
        ignoreConstraints: Boolean = false,
        isManualTrigger: Boolean = false
    ): CipherSiloResult<BackupCycleReport> = withContext(Dispatchers.IO) {
        checkPreflightConstraints(preferences, ignoreConstraints)?.let { err ->
            _syncState.update { it.copy(statusMessage = err.message, lastError = err) }
            return@withContext CipherSiloResult.Failure(err)
        }
        if (!syncMutex.tryLock()) {
            return@withContext CipherSiloResult.Failure(CipherSiloError.SyncError.SyncAlreadyRunning)
        }

        var finishedCleanly = false
        try {
            pauseRequested = false
            _syncState.update { it.copy(isSyncing = true, statusMessage = "Pulling remote changes...", lastError = null) }
            onProgress?.invoke(UploadProgressUpdate(phase = "Pulling remote changes...", indeterminate = true))

            // Re-queue previously paused upload tasks AND retryable failed upload tasks
            // (all FAILED on manual Sync Now; capped auto-retries on scheduled runs),
            // preserving saved multipart ETag checkpoints.
            val existingTasks = localStore.observeTransferQueue().first()
            for (task in existingTasks) {
                val shouldRequeue = task.direction == TransferDirection.UPLOAD && (
                    task.status == TransferStatus.PAUSED ||
                        (task.status == TransferStatus.FAILED && (isManualTrigger || task.retryCount < MAX_AUTO_RETRIES))
                    )
                if (shouldRequeue) {
                    localStore.upsertTransferTask(task.copy(status = TransferStatus.QUEUED, lastError = null))
                }
            }

            // 1. Pull first.
            val pull = when (val p = journalEngine.pullRemoteChanges(masterKey)) {
                is CipherSiloResult.Success -> p.value
                is CipherSiloResult.Failure -> {
                    _syncState.update { it.copy(isSyncing = false, statusMessage = p.error.message, lastError = p.error) }
                    finishedCleanly = true
                    return@withContext p
                }
            }

            if (pauseRequested) {
                _syncState.update { it.copy(isSyncing = false, activeUploads = 0, statusMessage = "Paused") }
                finishedCleanly = true
                return@withContext CipherSiloResult.Success(BackupCycleReport(0, 0, 0, null, null, wasPaused = true))
            }

            // 2. Reconcile deleted local media (Hard Guardrail #3: local delete NEVER propagates!).
            _syncState.update { it.copy(statusMessage = "Checking local media...") }
            onProgress?.invoke(UploadProgressUpdate(phase = "Checking local media...", indeterminate = true))
            val reconciled = reconcileDeletedLocalFiles()

            if (pauseRequested) {
                _syncState.update { it.copy(isSyncing = false, activeUploads = 0, statusMessage = "Paused") }
                finishedCleanly = true
                return@withContext CipherSiloResult.Success(BackupCycleReport(reconciled, 0, 0, null, null, wasPaused = true))
            }

            // 3. Incremental scan + streaming BLAKE3 dedup + enqueue new uploads.
            onProgress?.invoke(UploadProgressUpdate(phase = "Scanning folders for new files...", indeterminate = true))
            val scanOutcome = scanAndEnqueueRules(masterKey, isManualTrigger = isManualTrigger)
            val deduplicated = scanOutcome.deduplicatedCount

            // 4. Resumable streaming upload queue execution.
            val pendingUploads = localStore.getPendingTransfers()
                .filter { it.direction == TransferDirection.UPLOAD }
            _syncState.update {
                it.copy(
                    activeUploads = pendingUploads.size,
                    statusMessage = if (pendingUploads.isEmpty()) "Finalizing..." else "Uploading 0 of ${pendingUploads.size}..."
                )
            }

            var uploadedCount = 0
            var failedCount = 0
            var hasTransientFailure = false
            var lastUploadError: CipherSiloError? = null
            var uploadsSinceFlush = 0
            var lastFlushedSeq: Long? = null
            var pausedMidCycle = false
            for ((index, task) in pendingUploads.withIndex()) {
                if (pauseRequested) {
                    localStore.upsertTransferTask(task.copy(status = TransferStatus.PAUSED))
                    pausedMidCycle = true
                    break
                }
                val label = task.displayName.ifBlank { "file ${index + 1}" }
                _syncState.update {
                    it.copy(
                        activeUploads = pendingUploads.size - index,
                        statusMessage = "Uploading ${index + 1} of ${pendingUploads.size}: $label"
                    )
                }
                onProgress?.invoke(
                    UploadProgressUpdate(
                        phase = "Uploading",
                        itemIndex = index + 1,
                        totalItems = pendingUploads.size,
                        displayName = label,
                        bytesTransferred = task.bytesTransferred,
                        totalBytes = task.totalBytes,
                        indeterminate = task.totalBytes <= 0L
                    )
                )
                val uploadRes = processUploadTask(
                    masterKey = masterKey,
                    task = task,
                    itemIndex = index + 1,
                    totalItems = pendingUploads.size,
                    onAfterPartCheckpoint = onAfterPartCheckpoint,
                    onProgress = onProgress
                )
                when (uploadRes) {
                    is CipherSiloResult.Success -> {
                        if (pauseRequested) {
                            pausedMidCycle = true
                            break
                        }
                        uploadedCount++
                        uploadsSinceFlush++
                        if (journalFlushBatchSize > 0 && uploadsSinceFlush >= journalFlushBatchSize) {
                            when (val batchFlush = journalEngine.flushPendingJournal(masterKey)) {
                                is CipherSiloResult.Success -> {
                                    lastFlushedSeq = batchFlush.value ?: lastFlushedSeq
                                    uploadsSinceFlush = 0
                                }
                                is CipherSiloResult.Failure -> {
                                    _syncState.update {
                                        it.copy(
                                            isSyncing = false,
                                            activeUploads = 0,
                                            statusMessage = batchFlush.error.message,
                                            lastError = batchFlush.error
                                        )
                                    }
                                    finishedCleanly = true
                                    return@withContext batchFlush
                                }
                            }
                        }
                    }
                    is CipherSiloResult.Failure -> {
                        failedCount++
                        lastUploadError = uploadRes.error
                        if (isTransientRetryable(uploadRes.error)) {
                            hasTransientFailure = true
                        }
                        val isFatal = uploadRes.error is CipherSiloError.AuthError ||
                            uploadRes.error is CipherSiloError.StorageError.BucketNotFound
                        if (isFatal) {
                            break
                        }
                    }
                }
            }

            // 5. Batched journal flush for any remaining mutations (Hard Guardrail #6).
            val shouldFlush = (!pausedMidCycle && failedCount == 0) || uploadedCount > 0 || uploadsSinceFlush > 0
            val flushedSeq = if (shouldFlush) {
                _syncState.update { it.copy(statusMessage = "Syncing encrypted index...") }
                when (val flushed = journalEngine.flushPendingJournal(masterKey)) {
                    is CipherSiloResult.Success -> flushed.value ?: lastFlushedSeq
                    is CipherSiloResult.Failure -> {
                        _syncState.update { it.copy(isSyncing = false, activeUploads = 0, statusMessage = flushed.error.message, lastError = flushed.error) }
                        finishedCleanly = true
                        return@withContext flushed
                    }
                }
            } else {
                lastFlushedSeq
            }

            if (pausedMidCycle) {
                _syncState.update {
                    it.copy(
                        isSyncing = false,
                        activeUploads = 0,
                        statusMessage = "Paused",
                        lastError = null
                    )
                }
                finishedCleanly = true
                return@withContext CipherSiloResult.Success(
                    BackupCycleReport(reconciled, deduplicated, uploadedCount, flushedSeq, null, failedCount = failedCount, wasPaused = true, hasTransientFailure = hasTransientFailure)
                )
            }

            // Advance rule scan cursors ONLY after scanning AND uploading succeed cleanly.
            if (failedCount == 0) {
                for ((_, entry) in scanOutcome.pendingRuleCursors) {
                    val (rule, maxModSec) = entry
                    if (maxModSec > (rule.lastScanCursor?.toLongOrNull() ?: 0L)) {
                        localStore.upsertBackupRule(rule.copy(lastScanCursor = maxModSec.toString()))
                    }
                }
            }

            // 6. Snapshot compaction if threshold reached.
            val uncompacted = pull.uncompactedJournalCount + if (flushedSeq != null) 1 else 0
            val snapshotKey = when (val comp = journalEngine.compactIfNeeded(masterKey, uncompacted)) {
                is CipherSiloResult.Success -> comp.value
                is CipherSiloResult.Failure -> {
                    _syncState.update { it.copy(isSyncing = false, activeUploads = 0, statusMessage = comp.error.message, lastError = comp.error) }
                    finishedCleanly = true
                    return@withContext comp
                }
            }

            if (failedCount > 0) {
                val errMsg = lastUploadError?.message ?: "$failedCount file(s) failed to upload"
                _syncState.update {
                    it.copy(
                        isSyncing = false,
                        activeUploads = 0,
                        lastSyncedAtEpochMs = if (uploadedCount > 0) clockEpochMs() else it.lastSyncedAtEpochMs,
                        pendingJournalOps = 0,
                        statusMessage = errMsg,
                        lastError = lastUploadError
                    )
                }
                finishedCleanly = true
                return@withContext if (uploadedCount == 0 && lastUploadError != null) {
                    CipherSiloResult.Failure(lastUploadError)
                } else {
                    CipherSiloResult.Success(
                        BackupCycleReport(
                            reconciledMissingLocal = reconciled,
                            deduplicatedCount = deduplicated,
                            uploadedCount = uploadedCount,
                            flushedJournalSeq = flushedSeq,
                            createdSnapshotKey = snapshotKey,
                            failedCount = failedCount,
                            hasTransientFailure = hasTransientFailure
                        )
                    )
                }
            }

            journalEngine.publishDeviceProfile(
                masterKey,
                DeviceProfile(
                    deviceId = localDeviceId,
                    friendlyName = deviceFriendlyName,
                    appVersion = appVersion,
                    lastSyncEpochMs = clockEpochMs(),
                    platform = "Android"
                )
            )
            runCatching { journalEngine.pullDeviceProfiles(masterKey) }

            _syncState.update {
                it.copy(
                    isSyncing = false,
                    activeUploads = 0,
                    lastSyncedAtEpochMs = clockEpochMs(),
                    pendingJournalOps = 0,
                    statusMessage = "Up to date",
                    lastError = null
                )
            }

            finishedCleanly = true
            CipherSiloResult.Success(
                BackupCycleReport(
                    reconciledMissingLocal = reconciled,
                    deduplicatedCount = deduplicated,
                    uploadedCount = uploadedCount,
                    flushedJournalSeq = flushedSeq,
                    createdSnapshotKey = snapshotKey
                )
            )
        } finally {
            syncMutex.unlock()
            if (!finishedCleanly) {
                _syncState.update {
                    it.copy(
                        isSyncing = false,
                        activeUploads = 0,
                        statusMessage = if (pauseRequested) "Paused" else "Ready"
                    )
                }
                withContext(NonCancellable) {
                    runCatching { reconcileStaleRunningTasks(markAsPaused = pauseRequested) }
                }
            }
        }
    }

    /**
     * Lightweight local MediaStore presence check for all active vault files.
     * Never creates tombstones and never deletes remote cloud blobs.
     */
    suspend fun reconcileLocalPresence(): Int = withContext(Dispatchers.IO) {
        var changed = 0
        val now = clockEpochMs()
        for (record in localStore.getAllFileRecordsIncludingDeleted()) {
            val file = record.file
            if (file.isDeleted) continue
            val uri = file.localUri
            if (uri != null) {
                if (mediaSource.exists(uri)) {
                    if (file.localPresenceState != LocalPresenceState.LOCAL_AND_BACKED_UP) {
                        localStore.upsertFileRecord(
                            record.copy(
                                file = file.copy(
                                    localPresenceState = LocalPresenceState.LOCAL_AND_BACKED_UP,
                                    localLastCheckedAtEpochMs = now
                                )
                            )
                        )
                        changed++
                    }
                } else if (file.localPresenceState != LocalPresenceState.CLOUD_ONLY) {
                    localStore.upsertFileRecord(
                        record.copy(
                            file = file.copy(
                                localUri = null,
                                localPresenceState = LocalPresenceState.CLOUD_ONLY,
                                localLastCheckedAtEpochMs = now
                            )
                        )
                    )
                    changed++
                }
            }
        }
        changed
    }

    private suspend fun reconcileDeletedLocalFiles(): Int = reconcileLocalPresence()

    private suspend fun scanAndEnqueueRules(
        masterKey: MasterKey,
        isManualTrigger: Boolean
    ): ScanRulesOutcome {
        var deduplicated = 0
        val allQueue = localStore.observeTransferQueue().first()
        val existingQueueUris = allQueue
            .filter {
                it.direction == TransferDirection.UPLOAD &&
                    it.status in setOf(
                        TransferStatus.QUEUED,
                        TransferStatus.RUNNING,
                        TransferStatus.PAUSED,
                        TransferStatus.FAILED
                    )
            }
            .map { it.localUri }
            .toMutableSet()
        val knownLocalByUriAndSize = localStore.getAllFileRecordsIncludingDeleted()
            .asSequence()
            .filter {
                !it.file.isDeleted &&
                    it.file.localPresenceState == LocalPresenceState.LOCAL_AND_BACKED_UP &&
                    !it.file.localUri.isNullOrBlank()
            }
            .map { it.file.localUri!! to it.file.plainSizeBytes }
            .toSet()

        val mainRootId = localStore.getMainRootFolder()?.folderId ?: VaultBootstrapper.MAIN_ROOT_FOLDER_ID
        val now = clockEpochMs()
        val pendingRuleCursors = linkedMapOf<String, Pair<com.calebms.ciphersilo.core.model.BackupRule, Long>>()

        for (rule in localStore.getBackupRules().filter { it.enabled }) {
            // For SAF_TREE, FS_PATH, manual Sync Now, or first scan, do a full local metadata walk
            // so files copied/moved with historical lastModified timestamps are never missed.
            // Already-backed-up (localUri, sizeBytes) files are skipped without re-hashing!
            val needsFullMetadataSweep = isManualTrigger ||
                rule.lastScanCursor.isNullOrBlank() ||
                rule.sourceType == com.calebms.ciphersilo.core.model.BackupSourceType.SAF_TREE ||
                rule.sourceType == com.calebms.ciphersilo.core.model.BackupSourceType.FS_PATH
            val scanRuleArg = if (needsFullMetadataSweep) rule.copy(lastScanCursor = null) else rule
            val candidates = runCatching { mediaSource.scanRule(scanRuleArg) }.getOrDefault(emptyList())
            var maxModSec = rule.lastScanCursor?.toLongOrNull() ?: 0L

            for (candidate in candidates) {
                if (candidate.dateModifiedEpochSec > maxModSec) {
                    maxModSec = candidate.dateModifiedEpochSec
                }
                if (candidate.localUri in existingQueueUris) continue
                if ((candidate.localUri to candidate.sizeBytes) in knownLocalByUriAndSize) continue

                val hashHex = runCatching {
                    computeStreamingBlake3Hex { mediaSource.openInputStream(candidate.localUri) }
                }.getOrNull() ?: continue
                val existing = localStore.findActiveFileByContentHash(hashHex)
                if (existing != null) {
                    // Already backed up — mark local presence without re-uploading!
                    val existingRec = localStore.getFileRecordById(existing.fileId)
                    if (existingRec != null) {
                        localStore.upsertFileRecord(
                            existingRec.copy(
                                file = existing.copy(
                                    localUri = candidate.localUri,
                                    localPresenceState = LocalPresenceState.LOCAL_AND_BACKED_UP,
                                    localLastCheckedAtEpochMs = now
                                )
                            )
                        )
                    }
                    deduplicated++
                    continue
                }

                val fileId = UUID.randomUUID().toString()
                val blobId = crypto.generateBlobId()
                val wrappedDek = crypto.generateFileDek().use { dek ->
                    when (val w = crypto.wrapFileDek(masterKey, fileId, blobId, dek)) {
                        is CipherSiloResult.Success -> w.value
                        is CipherSiloResult.Failure -> continue
                    }
                }
                val encryptedSize = CryptoConstants.computeEncryptedBlobSize(candidate.sizeBytes)
                val checkpoint = UploadCheckpointDto(
                    blobId = blobId,
                    encryptedDekBase64 = wrappedDek,
                    encryptedSizeBytes = encryptedSize,
                    contentHashHex = hashHex,
                    displayName = candidate.displayName,
                    mimeType = candidate.mimeType,
                    plainSizeBytes = candidate.sizeBytes,
                    originalCreatedAtEpochMs = candidate.dateAddedEpochMs
                )
                val task = TransferTask(
                    taskId = UUID.randomUUID().toString(),
                    direction = TransferDirection.UPLOAD,
                    fileId = fileId,
                    localUri = candidate.localUri,
                    targetFolderId = rule.targetFolderId.ifBlank { mainRootId },
                    status = TransferStatus.QUEUED,
                    bytesTransferred = 0L,
                    totalBytes = encryptedSize,
                    retryCount = 0,
                    s3MultipartUploadId = null,
                    partCheckpointsJson = json.encodeToString(checkpoint),
                    lastError = null,
                    createdAtEpochMs = now,
                    displayName = candidate.displayName,
                    mimeType = candidate.mimeType
                )
                localStore.upsertTransferTask(task)
                existingQueueUris.add(candidate.localUri)
            }

            if (maxModSec > (rule.lastScanCursor?.toLongOrNull() ?: 0L)) {
                pendingRuleCursors[rule.ruleId] = rule to maxModSec
            }
        }
        return ScanRulesOutcome(deduplicated, pendingRuleCursors)
    }

    /**
     * Resolves real SAF/document metadata, computes streaming BLAKE3 digest (deduplicating against
     * existing active files), wraps a fresh per-file DEK, and persists a complete upload checkpoint
     * BEFORE `AutoBackupWorker` begins. Returns `Success(null)` if the file is already backed up.
     */
    suspend fun prepareManualUploadTask(
        masterKey: MasterKey,
        localUri: String,
        targetFolderId: String
    ): CipherSiloResult<TransferTask?> = withContext(Dispatchers.IO) {
        val now = clockEpochMs()
        val candidate = resolveCandidateOrFallback(localUri, now)
            ?: return@withContext CipherSiloResult.Failure(
                CipherSiloError.SyncError.SourceUnavailable("Could not read the selected file.")
            )
        val mainRootId = localStore.getMainRootFolder()?.folderId ?: VaultBootstrapper.MAIN_ROOT_FOLDER_ID
        val effectiveFolderId = targetFolderId.ifBlank { mainRootId }

        val (hashHex, measuredBytes) = try {
            computeStreamingBlake3AndLength { mediaSource.openInputStream(localUri) }
        } catch (_: Throwable) {
            return@withContext CipherSiloResult.Failure(
                CipherSiloError.SyncError.SourceUnavailable("Could not read \"${candidate.displayName}\".")
            )
        }
        val plainSize = if (candidate.sizeBytes > 0L) candidate.sizeBytes else measuredBytes

        val existing = localStore.findActiveFileByContentHash(hashHex)
        if (existing != null) {
            val existingRec = localStore.getFileRecordById(existing.fileId)
            if (existingRec != null) {
                localStore.upsertFileRecord(
                    existingRec.copy(
                        file = existing.copy(
                            localUri = localUri,
                            localPresenceState = LocalPresenceState.LOCAL_AND_BACKED_UP,
                            localLastCheckedAtEpochMs = now
                        )
                    )
                )
            }
            return@withContext CipherSiloResult.Success(null)
        }

        val fileId = UUID.randomUUID().toString()
        val blobId = crypto.generateBlobId()
        val wrappedDek = crypto.generateFileDek().use { dek ->
            when (val w = crypto.wrapFileDek(masterKey, fileId, blobId, dek)) {
                is CipherSiloResult.Success -> w.value
                is CipherSiloResult.Failure -> return@withContext w
            }
        }
        val encryptedSize = CryptoConstants.computeEncryptedBlobSize(plainSize)
        val checkpoint = UploadCheckpointDto(
            blobId = blobId,
            encryptedDekBase64 = wrappedDek,
            encryptedSizeBytes = encryptedSize,
            contentHashHex = hashHex,
            displayName = candidate.displayName,
            mimeType = candidate.mimeType,
            plainSizeBytes = plainSize,
            originalCreatedAtEpochMs = candidate.dateAddedEpochMs
        )
        val task = TransferTask(
            taskId = UUID.randomUUID().toString(),
            direction = TransferDirection.UPLOAD,
            fileId = fileId,
            localUri = localUri,
            targetFolderId = effectiveFolderId,
            status = TransferStatus.QUEUED,
            bytesTransferred = 0L,
            totalBytes = encryptedSize,
            retryCount = 0,
            s3MultipartUploadId = null,
            partCheckpointsJson = json.encodeToString(checkpoint),
            lastError = null,
            createdAtEpochMs = now,
            displayName = candidate.displayName,
            mimeType = candidate.mimeType
        )
        localStore.upsertTransferTask(task)
        CipherSiloResult.Success(task)
    }

    private suspend fun resolveCandidateOrFallback(localUri: String, now: Long): LocalMediaCandidate? {
        mediaSource.resolveDocumentMetadata(localUri)?.let { return it }
        if (!mediaSource.exists(localUri)) return null
        val fallbackName = runCatching {
            java.net.URLDecoder.decode(
                localUri.substringAfterLast('/'),
                java.nio.charset.StandardCharsets.UTF_8.name()
            )
        }.getOrDefault(localUri.substringAfterLast('/'))
            .substringAfterLast(':')
            .ifBlank { "Selected file" }
        return LocalMediaCandidate(
            localUri = localUri,
            displayName = fallbackName,
            mimeType = inferMimeTypeFromFileName(fallbackName),
            sizeBytes = 0L,
            dateAddedEpochMs = now,
            dateModifiedEpochSec = now / 1000L,
            relativePath = ""
        )
    }

    private suspend fun rebuildCheckpointForLegacyTask(
        masterKey: MasterKey,
        task: TransferTask
    ): CipherSiloResult<Pair<TransferTask, UploadCheckpointDto>> {
        val now = clockEpochMs()
        val candidate = resolveCandidateOrFallback(task.localUri, now)
            ?: return CipherSiloResult.Failure(
                CipherSiloError.SyncError.SourceUnavailable(
                    "Source file is no longer accessible. Please re-select the file."
                )
            )
        val (hashHex, measuredBytes) = try {
            computeStreamingBlake3AndLength { mediaSource.openInputStream(task.localUri) }
        } catch (_: Throwable) {
            return CipherSiloResult.Failure(
                CipherSiloError.SyncError.SourceUnavailable(
                    "Source file is no longer accessible. Please re-select the file."
                )
            )
        }
        val plainSize = if (candidate.sizeBytes > 0L) candidate.sizeBytes else measuredBytes
        val fileId = task.fileId ?: UUID.randomUUID().toString()
        val blobId = crypto.generateBlobId()
        val wrappedDek = crypto.generateFileDek().use { dek ->
            when (val w = crypto.wrapFileDek(masterKey, fileId, blobId, dek)) {
                is CipherSiloResult.Success -> w.value
                is CipherSiloResult.Failure -> return w
            }
        }
        val encryptedSize = CryptoConstants.computeEncryptedBlobSize(plainSize)
        val checkpoint = UploadCheckpointDto(
            blobId = blobId,
            encryptedDekBase64 = wrappedDek,
            encryptedSizeBytes = encryptedSize,
            contentHashHex = hashHex,
            displayName = candidate.displayName,
            mimeType = candidate.mimeType,
            plainSizeBytes = plainSize,
            originalCreatedAtEpochMs = candidate.dateAddedEpochMs
        )
        val repairedTask = task.copy(
            fileId = fileId,
            totalBytes = encryptedSize,
            partCheckpointsJson = json.encodeToString(checkpoint),
            displayName = candidate.displayName,
            mimeType = candidate.mimeType,
            lastError = null
        )
        localStore.upsertTransferTask(repairedTask)
        return CipherSiloResult.Success(repairedTask to checkpoint)
    }

    private suspend fun processUploadTask(
        masterKey: MasterKey,
        task: TransferTask,
        itemIndex: Int,
        totalItems: Int,
        onAfterPartCheckpoint: (suspend (partNumber: Int) -> Unit)?,
        onProgress: (suspend (UploadProgressUpdate) -> Unit)?
    ): CipherSiloResult<Unit> {
        var effectiveTask = task
        var checkpoint: UploadCheckpointDto
        val rawCheckpoint = task.partCheckpointsJson
        if (rawCheckpoint.isNullOrBlank()) {
            when (val rebuilt = rebuildCheckpointForLegacyTask(masterKey, task)) {
                is CipherSiloResult.Success -> {
                    effectiveTask = rebuilt.value.first
                    checkpoint = rebuilt.value.second
                }
                is CipherSiloResult.Failure -> {
                    localStore.upsertTransferTask(
                        task.copy(
                            status = TransferStatus.FAILED,
                            lastError = rebuilt.error.message,
                            retryCount = task.retryCount + 1
                        )
                    )
                    return rebuilt
                }
            }
        } else {
            checkpoint = try {
                json.decodeFromString<UploadCheckpointDto>(rawCheckpoint)
            } catch (_: Throwable) {
                when (val rebuilt = rebuildCheckpointForLegacyTask(masterKey, task)) {
                    is CipherSiloResult.Success -> {
                        effectiveTask = rebuilt.value.first
                        checkpoint = rebuilt.value.second
                    }
                    is CipherSiloResult.Failure -> {
                        localStore.upsertTransferTask(
                            task.copy(
                                status = TransferStatus.FAILED,
                                lastError = rebuilt.error.message,
                                retryCount = task.retryCount + 1
                            )
                        )
                        return rebuilt
                    }
                }
                checkpoint
            }
        }
        val fileId = effectiveTask.fileId ?: UUID.randomUUID().toString()
        val blobKey = CryptoConstants.blobObjectKey(checkpoint.blobId)

        var runningTask = effectiveTask.copy(status = TransferStatus.RUNNING)
        localStore.upsertTransferTask(runningTask)

        val dek = when (val unwrapped = crypto.unwrapFileDek(masterKey, fileId, checkpoint.blobId, checkpoint.encryptedDekBase64)) {
            is CipherSiloResult.Success -> unwrapped.value
            is CipherSiloResult.Failure -> {
                localStore.upsertTransferTask(runningTask.copy(status = TransferStatus.FAILED, lastError = unwrapped.error.message, retryCount = runningTask.retryCount + 1))
                return unwrapped
            }
        }

        val existingMultipart = if (checkpoint.uploadId != null) {
            MultipartCheckpoint(checkpoint.uploadId!!, checkpoint.completedParts)
        } else {
            null
        }

        var thumbUploadedBytes: Long? = null
        val uploadResult = dek.use { fileDek ->
            val encStream = EncryptingBlobInputStream(
                crypto = crypto,
                blobId = checkpoint.blobId,
                fileDek = fileDek,
                plaintextInput = mediaSource.openInputStream(task.localUri)
            )
            val blobRes = encStream.use { stream ->
                uploader.uploadEncryptedBlob(
                    storage = storage,
                    key = blobKey,
                    totalEncryptedSize = checkpoint.encryptedSizeBytes,
                    encryptedStream = stream,
                    existingCheckpoint = existingMultipart,
                    listener = object : MultipartCheckpointListener {
                        override suspend fun onUploadInitiated(uploadId: String) {
                            checkpoint = checkpoint.copy(uploadId = uploadId)
                            runningTask = runningTask.copy(
                                s3MultipartUploadId = uploadId,
                                partCheckpointsJson = json.encodeToString(checkpoint)
                            )
                            localStore.upsertTransferTask(runningTask)
                        }

                        override suspend fun onPartUploaded(partNumber: Int, etag: String) {
                            val updatedParts = checkpoint.completedParts + (partNumber to etag)
                            checkpoint = checkpoint.copy(completedParts = updatedParts)
                            val approxBytes = minOf(
                                checkpoint.encryptedSizeBytes,
                                updatedParts.size.toLong() * ResumableMultipartUploader.FIRST_PART_MAX_BYTES.toLong()
                            )
                            runningTask = runningTask.copy(
                                bytesTransferred = approxBytes,
                                partCheckpointsJson = json.encodeToString(checkpoint)
                            )
                            localStore.upsertTransferTask(runningTask)
                            onProgress?.invoke(
                                UploadProgressUpdate(
                                    phase = "Uploading",
                                    itemIndex = itemIndex,
                                    totalItems = totalItems,
                                    displayName = checkpoint.displayName,
                                    bytesTransferred = approxBytes,
                                    totalBytes = checkpoint.encryptedSizeBytes,
                                    indeterminate = false
                                )
                            )
                            onAfterPartCheckpoint?.invoke(partNumber)
                        }
                    }
                )
            }
            if (blobRes is CipherSiloResult.Success) {
                // Best-effort encrypted WebP thumbnail upload BEFORE committing journal record.
                thumbUploadedBytes = tryUploadEncryptedThumbnail(
                    blobId = checkpoint.blobId,
                    fileDek = fileDek,
                    localUri = task.localUri,
                    mimeType = checkpoint.mimeType,
                    displayName = checkpoint.displayName
                )
            }
            blobRes
        }

        return when (uploadResult) {
            is CipherSiloResult.Success -> {
                val now = clockEpochMs()
                journalEngine.recordLocalFileMutation(
                    VaultFile(
                        fileId = fileId,
                        folderId = task.targetFolderId,
                        blobId = checkpoint.blobId,
                        encryptedDekBase64 = checkpoint.encryptedDekBase64,
                        displayName = checkpoint.displayName,
                        mimeType = checkpoint.mimeType,
                        plainSizeBytes = checkpoint.plainSizeBytes,
                        encryptedSizeBytes = checkpoint.encryptedSizeBytes,
                        chunkSizeBytes = CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES,
                        contentHashHex = checkpoint.contentHashHex,
                        originalCreatedAtEpochMs = checkpoint.originalCreatedAtEpochMs,
                        updatedAtEpochMs = now,
                        isDeleted = false,
                        localUri = task.localUri,
                        localPresenceState = LocalPresenceState.LOCAL_AND_BACKED_UP,
                        localLastCheckedAtEpochMs = now,
                        hasThumbnail = thumbUploadedBytes != null,
                        thumbEncryptedSizeBytes = thumbUploadedBytes
                    )
                )
                localStore.upsertTransferTask(
                    runningTask.copy(
                        status = TransferStatus.COMPLETED,
                        bytesTransferred = checkpoint.encryptedSizeBytes,
                        lastError = null,
                        displayName = checkpoint.displayName,
                        mimeType = checkpoint.mimeType
                    )
                )
                onProgress?.invoke(
                    UploadProgressUpdate(
                        phase = "Uploading",
                        itemIndex = itemIndex,
                        totalItems = totalItems,
                        displayName = checkpoint.displayName,
                        bytesTransferred = checkpoint.encryptedSizeBytes,
                        totalBytes = checkpoint.encryptedSizeBytes,
                        indeterminate = false
                    )
                )
                CipherSiloResult.Success(Unit)
            }
            is CipherSiloResult.Failure -> {
                if (pauseRequested) {
                    localStore.upsertTransferTask(
                        runningTask.copy(
                            status = TransferStatus.PAUSED,
                            lastError = null,
                            displayName = checkpoint.displayName,
                            mimeType = checkpoint.mimeType
                        )
                    )
                    CipherSiloResult.Success(Unit)
                } else {
                    localStore.upsertTransferTask(
                        runningTask.copy(
                            status = TransferStatus.FAILED,
                            lastError = uploadResult.error.message,
                            retryCount = runningTask.retryCount + 1,
                            displayName = checkpoint.displayName,
                            mimeType = checkpoint.mimeType
                        )
                    )
                    uploadResult
                }
            }
        }
    }

    private suspend fun tryUploadEncryptedThumbnail(
        blobId: String,
        fileDek: com.calebms.ciphersilo.core.model.FileDek,
        localUri: String,
        mimeType: String,
        displayName: String
    ): Long? {
        return try {
            val webp = thumbnailGenerator.generateWebpThumbnail(localUri, mimeType, displayName)
                ?: return null
            if (webp.isEmpty()) return null
            val encrypted = when (val enc = crypto.encryptThumbnail(blobId, fileDek, webp)) {
                is CipherSiloResult.Success -> enc.value
                is CipherSiloResult.Failure -> return null
            }
            val thumbKey = CryptoConstants.thumbObjectKey(blobId)
            when (
                storage.putObject(
                    key = thumbKey,
                    contentLength = encrypted.size.toLong(),
                    contentType = "application/octet-stream"
                ) { ByteArrayInputStream(encrypted) }
            ) {
                is CipherSiloResult.Success -> encrypted.size.toLong()
                is CipherSiloResult.Failure -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun computeStreamingBlake3Hex(openStream: () -> InputStream): String =
        computeStreamingBlake3AndLength(openStream).first

    private fun computeStreamingBlake3AndLength(openStream: () -> InputStream): Pair<String, Long> {
        val hasher = Blake3.initHash()
        val buf = ByteArray(256 * 1024)
        var totalBytes = 0L
        openStream().use { input ->
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                totalBytes += read.toLong()
                if (read == buf.size) hasher.update(buf) else hasher.update(buf, 0, read)
            }
        }
        val digest = ByteArray(32)
        hasher.doFinalize(digest)
        return digest.joinToString("") { "%02x".format(it) } to totalBytes
    }

    companion object {
        const val DEFAULT_JOURNAL_FLUSH_BATCH_SIZE = 20
        const val MAX_AUTO_RETRIES = 5
    }
}
