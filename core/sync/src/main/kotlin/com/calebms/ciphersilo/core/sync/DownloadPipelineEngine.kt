package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.database.VaultLocalStore
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.CryptoEngine
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.MasterKey
import com.calebms.ciphersilo.core.model.StorageProvider
import com.calebms.ciphersilo.core.model.TransferDirection
import com.calebms.ciphersilo.core.model.TransferStatus
import com.calebms.ciphersilo.core.model.TransferTask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.apache.commons.codec.digest.Blake3
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

data class DownloadProgressUpdate(
    val displayName: String,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val indeterminate: Boolean = false
)

data class DownloadDrainReport(
    val completedCount: Int,
    val failedCount: Int,
    val lastDisplayName: String? = null,
    val lastMimeType: String? = null,
    val lastExportedUri: String? = null,
    val lastError: String? = null
)

private data class DownloadTaskOutcome(
    val completed: Boolean,
    val failed: Boolean = false,
    val displayName: String? = null,
    val mimeType: String? = null,
    val exportedUri: String? = null,
    val errorMessage: String? = null
)

/**
 * Dedicated, immediate download queue engine completely decoupled from auto-backup scheduling,
 * `syncPaused`, `WIFI_ONLY`, and `requiresCharging`.
 *
 * Security & integrity invariants:
 * - Decrypts strictly to app-private `tempDir/<taskId>.tmp`.
 * - Verifies BOTH XChaCha20-Poly1305 chunk authentication tags AND plaintext BLAKE3-256 digest
 *   before calling [exporter].
 * - Always deletes `.tmp` on failure, cancellation, or completion.
 * - Never silently marks a task `PAUSED` on failure — uses `FAILED` with a clear `lastError`.
 */
class DownloadPipelineEngine(
    private val storage: StorageProvider,
    private val crypto: CryptoEngine,
    private val localStore: VaultLocalStore,
    private val tempDir: File,
    private val exporter: LocalFileExporter,
    private val masterKeyProvider: () -> MasterKey?,
    private val clockEpochMs: () -> Long = System::currentTimeMillis,
    private val onFileSaved: (displayName: String) -> Unit = {}
) {
    private val downloadMutex = Mutex()
    private val activeTaskJobs = ConcurrentHashMap<String, Job>()

    suspend fun drainDownloadQueue(): CipherSiloResult<Int> =
        when (val res = drainDownloadQueueWithReport()) {
            is CipherSiloResult.Success -> CipherSiloResult.Success(res.value.completedCount)
            is CipherSiloResult.Failure -> res
        }

    suspend fun drainDownloadQueueWithReport(
        onProgress: (suspend (DownloadProgressUpdate) -> Unit)? = null
    ): CipherSiloResult<DownloadDrainReport> = withContext(Dispatchers.IO) {
        if (!downloadMutex.tryLock()) {
            return@withContext CipherSiloResult.Success(DownloadDrainReport(completedCount = 0, failedCount = 0))
        }
        var completedCount = 0
        var failedCount = 0
        var lastDisplayName: String? = null
        var lastMimeType: String? = null
        var lastExportedUri: String? = null
        var lastError: String? = null
        try {
            if (!tempDir.exists()) tempDir.mkdirs()
            while (true) {
                val nextTask = localStore.getPendingTransfers()
                    .firstOrNull {
                        it.direction == TransferDirection.DOWNLOAD &&
                            it.status == TransferStatus.QUEUED
                    } ?: break

                when (val result = processDownloadTask(nextTask, onProgress)) {
                    is CipherSiloResult.Success -> {
                        val outcome = result.value
                        if (outcome.completed) {
                            completedCount++
                            lastDisplayName = outcome.displayName
                            lastMimeType = outcome.mimeType
                            lastExportedUri = outcome.exportedUri
                        } else if (outcome.failed) {
                            failedCount++
                            lastError = outcome.errorMessage
                        }
                    }
                    is CipherSiloResult.Failure -> {
                        failedCount++
                        lastError = result.error.message
                        break
                    }
                }
            }
            CipherSiloResult.Success(
                DownloadDrainReport(
                    completedCount = completedCount,
                    failedCount = failedCount,
                    lastDisplayName = lastDisplayName,
                    lastMimeType = lastMimeType,
                    lastExportedUri = lastExportedUri,
                    lastError = lastError
                )
            )
        } finally {
            downloadMutex.unlock()
        }
    }

    suspend fun pauseAllDownloads() {
        val pending = localStore.getPendingTransfers().filter {
            it.direction == TransferDirection.DOWNLOAD &&
                (it.status == TransferStatus.QUEUED || it.status == TransferStatus.RUNNING)
        }
        for (task in pending) {
            pauseDownload(task.taskId)
        }
    }

    suspend fun cancelAllDownloads() {
        val pending = localStore.getPendingTransfers().filter {
            it.direction == TransferDirection.DOWNLOAD &&
                (it.status == TransferStatus.QUEUED || it.status == TransferStatus.RUNNING || it.status == TransferStatus.PAUSED)
        }
        for (task in pending) {
            cancelDownload(task.taskId)
        }
    }

    suspend fun pauseDownload(taskId: String) {
        val task = localStore.getTransferTask(taskId) ?: return
        if (task.direction != TransferDirection.DOWNLOAD) return
        localStore.upsertTransferTask(task.copy(status = TransferStatus.PAUSED))
        activeTaskJobs[taskId]?.cancel(CancellationException("Paused by user"))
    }

    suspend fun resumeDownload(taskId: String) {
        val task = localStore.getTransferTask(taskId) ?: return
        if (task.direction != TransferDirection.DOWNLOAD) return
        localStore.upsertTransferTask(task.copy(status = TransferStatus.QUEUED, lastError = null))
    }

    suspend fun cancelDownload(taskId: String) {
        val task = localStore.getTransferTask(taskId)
        if (task != null && task.direction == TransferDirection.DOWNLOAD) {
            localStore.upsertTransferTask(task.copy(status = TransferStatus.CANCELLED, lastError = null))
        }
        activeTaskJobs[taskId]?.cancel(CancellationException("Cancelled by user"))
        cleanupTempFile(taskId)
    }

    /** Resets stuck `RUNNING` downloads back to `QUEUED` on startup/worker stop; returns true if any queued downloads remain. */
    suspend fun reconcileStaleRunningDownloads(): Boolean {
        if (downloadMutex.isLocked) return false
        var hasQueued = false
        for (task in localStore.getPendingTransfers()) {
            if (task.direction != TransferDirection.DOWNLOAD) continue
            if (task.status == TransferStatus.RUNNING) {
                cleanupTempFile(task.taskId)
                localStore.upsertTransferTask(task.copy(status = TransferStatus.QUEUED, bytesTransferred = 0L))
                hasQueued = true
            } else if (task.status == TransferStatus.QUEUED) {
                hasQueued = true
            }
        }
        // Remove any orphaned .tmp files when no download worker is running.
        if (tempDir.exists()) {
            tempDir.listFiles()?.forEach { f ->
                if (f.name.endsWith(".tmp")) runCatching { f.delete() }
            }
        }
        return hasQueued
    }

    suspend fun findExistingDownloadTask(fileId: String): TransferTask? =
        localStore.observeTransferQueue().first().firstOrNull {
            it.direction == TransferDirection.DOWNLOAD &&
                it.fileId == fileId &&
                it.status in setOf(TransferStatus.QUEUED, TransferStatus.RUNNING, TransferStatus.PAUSED, TransferStatus.FAILED)
        }

    private suspend fun processDownloadTask(
        task: TransferTask,
        onProgress: (suspend (DownloadProgressUpdate) -> Unit)?
    ): CipherSiloResult<DownloadTaskOutcome> {
        val fileId = task.fileId ?: run {
            val err = "Missing file reference."
            localStore.upsertTransferTask(task.copy(status = TransferStatus.FAILED, lastError = err))
            return CipherSiloResult.Success(DownloadTaskOutcome(completed = false, failed = true, errorMessage = err))
        }
        val mk = masterKeyProvider() ?: run {
            localStore.upsertTransferTask(task.copy(status = TransferStatus.FAILED, lastError = "Vault is locked."))
            return CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
        }
        val record = localStore.getFileRecordById(fileId)
        val file = record?.file
        if (record == null || file == null || file.isDeleted) {
            val err = "File no longer exists in vault."
            localStore.upsertTransferTask(task.copy(status = TransferStatus.FAILED, lastError = err))
            return CipherSiloResult.Success(DownloadTaskOutcome(completed = false, failed = true, errorMessage = err))
        }

        val currentJob = currentCoroutineContext()[Job]
        if (currentJob != null) activeTaskJobs[task.taskId] = currentJob

        val tmpFile = File(tempDir, "${task.taskId}.tmp")
        var runningTask = task.copy(
            status = TransferStatus.RUNNING,
            bytesTransferred = 0L,
            totalBytes = file.plainSizeBytes,
            lastError = null,
            displayName = file.displayName,
            mimeType = file.mimeType
        )
        localStore.upsertTransferTask(runningTask)
        onProgress?.invoke(
            DownloadProgressUpdate(
                displayName = file.displayName,
                bytesTransferred = 0L,
                totalBytes = file.plainSizeBytes,
                indeterminate = file.plainSizeBytes <= 0L
            )
        )

        var lastPersistedBytes = 0L
        var lastPersistedAtMs = 0L
        val hasher = Blake3.initHash()

        return try {
            val dek = when (
                val unwrapped = crypto.unwrapFileDek(mk, file.fileId, file.blobId, file.encryptedDekBase64)
            ) {
                is CipherSiloResult.Success -> unwrapped.value
                is CipherSiloResult.Failure -> {
                    localStore.upsertTransferTask(
                        runningTask.copy(
                            status = TransferStatus.FAILED,
                            lastError = unwrapped.error.message,
                            retryCount = runningTask.retryCount + 1
                        )
                    )
                    return CipherSiloResult.Success(
                        DownloadTaskOutcome(completed = false, failed = true, errorMessage = unwrapped.error.message)
                    )
                }
            }

            if (!tempDir.exists()) tempDir.mkdirs()
            cleanupTempFile(task.taskId)

            val decryptResult = dek.use { fileDek ->
                val stream = when (val get = storage.getObject(CryptoConstants.blobObjectKey(file.blobId))) {
                    is CipherSiloResult.Success -> get.value
                    is CipherSiloResult.Failure -> return@use get
                }
                stream.use { input ->
                    FileOutputStream(tmpFile).use { fos ->
                        val verifyingOut = VerifyingProgressOutputStream(
                            delegate = fos,
                            hasher = hasher,
                            onCheckCancelled = {
                                val latestStatus = localStore.getTransferTask(task.taskId)?.status
                                latestStatus == TransferStatus.PAUSED || latestStatus == TransferStatus.CANCELLED
                            },
                            onProgress = { written ->
                                val now = System.currentTimeMillis()
                                if (written - lastPersistedBytes >= PROGRESS_BYTE_STEP ||
                                    now - lastPersistedAtMs >= PROGRESS_TIME_STEP_MS
                                ) {
                                    lastPersistedBytes = written
                                    lastPersistedAtMs = now
                                    runningTask = runningTask.copy(bytesTransferred = written)
                                    localStore.upsertTransferTask(runningTask)
                                    onProgress?.invoke(
                                        DownloadProgressUpdate(
                                            displayName = file.displayName,
                                            bytesTransferred = written,
                                            totalBytes = file.plainSizeBytes,
                                            indeterminate = file.plainSizeBytes <= 0L
                                        )
                                    )
                                }
                            }
                        )
                        crypto.decryptBlobStream(file.blobId, fileDek, input, verifyingOut)
                    }
                }
            }

            when (decryptResult) {
                is CipherSiloResult.Failure -> {
                    cleanupTempFile(task.taskId)
                    val latest = localStore.getTransferTask(task.taskId)
                    if (latest?.status == TransferStatus.PAUSED || latest?.status == TransferStatus.CANCELLED) {
                        return CipherSiloResult.Success(DownloadTaskOutcome(completed = false, failed = false))
                    }
                    localStore.upsertTransferTask(
                        runningTask.copy(
                            status = TransferStatus.FAILED,
                            lastError = decryptResult.error.message,
                            retryCount = runningTask.retryCount + 1
                        )
                    )
                    CipherSiloResult.Success(
                        DownloadTaskOutcome(completed = false, failed = true, errorMessage = decryptResult.error.message)
                    )
                }
                is CipherSiloResult.Success -> {
                    val digest = ByteArray(32)
                    hasher.doFinalize(digest)
                    val actualHashHex = digest.joinToString("") { "%02x".format(it) }
                    if (file.contentHashHex.isNotBlank() &&
                        !actualHashHex.equals(file.contentHashHex, ignoreCase = true)
                    ) {
                        cleanupTempFile(task.taskId)
                        val err = "Encrypted file integrity check failed."
                        localStore.upsertTransferTask(
                            runningTask.copy(
                                status = TransferStatus.FAILED,
                                lastError = err,
                                retryCount = runningTask.retryCount + 1
                            )
                        )
                        return CipherSiloResult.Success(
                            DownloadTaskOutcome(completed = false, failed = true, errorMessage = err)
                        )
                    }

                    val exportedUri = exporter.exportDecryptedFile(tmpFile, file.displayName, file.mimeType)
                    cleanupTempFile(task.taskId)

                    val now = clockEpochMs()
                    localStore.upsertFileRecord(
                        record.copy(
                            file = file.copy(
                                localUri = exportedUri,
                                localPresenceState = LocalPresenceState.LOCAL_AND_BACKED_UP,
                                localLastCheckedAtEpochMs = now
                            )
                        )
                    )
                    localStore.upsertTransferTask(
                        runningTask.copy(
                            status = TransferStatus.COMPLETED,
                            bytesTransferred = file.plainSizeBytes,
                            totalBytes = file.plainSizeBytes,
                            lastError = null
                        )
                    )
                    onFileSaved(file.displayName)
                    CipherSiloResult.Success(
                        DownloadTaskOutcome(
                            completed = true,
                            displayName = file.displayName,
                            mimeType = file.mimeType,
                            exportedUri = exportedUri
                        )
                    )
                }
            }
        } catch (ce: CancellationException) {
            cleanupTempFile(task.taskId)
            val latest = localStore.getTransferTask(task.taskId)
            if (latest != null &&
                latest.status != TransferStatus.PAUSED &&
                latest.status != TransferStatus.CANCELLED
            ) {
                localStore.upsertTransferTask(latest.copy(status = TransferStatus.QUEUED))
            }
            throw ce
        } catch (t: Throwable) {
            cleanupTempFile(task.taskId)
            val latest = localStore.getTransferTask(task.taskId)
            if (latest?.status == TransferStatus.PAUSED || latest?.status == TransferStatus.CANCELLED) {
                return CipherSiloResult.Success(DownloadTaskOutcome(completed = false, failed = false))
            }
            val reason = t.message?.take(120)?.takeIf { it.isNotBlank() } ?: "Download failed."
            localStore.upsertTransferTask(
                runningTask.copy(
                    status = TransferStatus.FAILED,
                    lastError = reason,
                    retryCount = runningTask.retryCount + 1
                )
            )
            CipherSiloResult.Success(DownloadTaskOutcome(completed = false, failed = true, errorMessage = reason))
        } finally {
            activeTaskJobs.remove(task.taskId)
        }
    }

    private fun cleanupTempFile(taskId: String) {
        runCatching {
            val f = File(tempDir, "$taskId.tmp")
            if (f.exists()) f.delete()
        }
    }

    private class VerifyingProgressOutputStream(
        private val delegate: OutputStream,
        private val hasher: Blake3,
        private val onCheckCancelled: suspend () -> Boolean,
        private val onProgress: suspend (Long) -> Unit
    ) : OutputStream() {
        private var totalWritten = 0L

        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            delegate.write(b, off, len)
            hasher.update(b, off, len)
            totalWritten += len.toLong()
            if (totalWritten % PROGRESS_BYTE_STEP < len) {
                kotlinx.coroutines.runBlocking {
                    if (onCheckCancelled()) throw CancellationException("Download paused or cancelled")
                    onProgress(totalWritten)
                }
            }
        }

        override fun flush() {
            delegate.flush()
            kotlinx.coroutines.runBlocking {
                onProgress(totalWritten)
            }
        }
    }

    companion object {
        private const val PROGRESS_BYTE_STEP = 128L * 1024L
        private const val PROGRESS_TIME_STEP_MS = 200L
    }
}
