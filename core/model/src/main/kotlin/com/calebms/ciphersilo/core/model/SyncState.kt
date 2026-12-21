package com.calebms.ciphersilo.core.model

enum class TransferDirection {
    UPLOAD,
    DOWNLOAD
}

enum class TransferStatus {
    QUEUED,
    RUNNING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class TransferTask(
    val taskId: String,
    val direction: TransferDirection,
    val fileId: String?,
    val localUri: String,
    val targetFolderId: String,
    val status: TransferStatus,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val retryCount: Int,
    val s3MultipartUploadId: String? = null,
    val partCheckpointsJson: String? = null,
    val lastError: String? = null,
    val createdAtEpochMs: Long,
    val displayName: String = "",
    val mimeType: String = ""
)

data class SyncState(
    val isSyncing: Boolean = false,
    val statusMessage: String = "Idle",
    val lastSyncedAtEpochMs: Long? = null,
    val activeUploads: Int = 0,
    val activeDownloads: Int = 0,
    val pendingJournalOps: Int = 0,
    val lastError: CipherSiloError? = null
)
