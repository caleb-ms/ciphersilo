package com.calebms.ciphersilo.core.database

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BackupSourceType
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.OperationClass
import com.calebms.ciphersilo.core.model.StorageOpType
import com.calebms.ciphersilo.core.model.TransferDirection
import com.calebms.ciphersilo.core.model.TransferStatus
import com.calebms.ciphersilo.core.model.TransferTask
import com.calebms.ciphersilo.core.model.UsageLedgerEvent
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder

@Entity(
    tableName = "folders",
    indices = [Index(value = ["parentId"])]
)
data class FolderEntity(
    @PrimaryKey val folderId: String,
    val parentId: String?,
    val name: String,
    val isMainRoot: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val isDeleted: Boolean,
    val modifiedByDeviceId: String
)

@Entity(
    tableName = "files",
    indices = [
        Index(value = ["folderId"]),
        Index(value = ["blobId"]),
        Index(value = ["contentHash"])
    ]
)
data class FileEntity(
    @PrimaryKey val fileId: String,
    val folderId: String,
    val blobId: String,
    val encryptedDek: String,
    val displayName: String,
    val mimeType: String,
    val plainSizeBytes: Long,
    val encryptedSizeBytes: Long,
    val chunkSize: Int,
    val contentHash: String,
    val originalCreatedAt: Long,
    val updatedAt: Long,
    val isDeleted: Boolean,
    val modifiedByDeviceId: String,
    val localUri: String?,
    val localPresenceState: String,
    val localLastCheckedAt: Long?,
    @ColumnInfo(defaultValue = "0") val hasThumbnail: Boolean = false,
    val thumbEncryptedSizeBytes: Long? = null
)

@Entity(tableName = "backup_rules")
data class BackupRuleEntity(
    @PrimaryKey val ruleId: String,
    val sourceType: String,
    val sourceIdentifier: String,
    val sourceLabel: String,
    val targetFolderId: String,
    val enabled: Boolean,
    val includeVideos: Boolean,
    val createdAt: Long,
    val lastScanCursor: String?
)

@Entity(
    tableName = "transfer_queue",
    indices = [Index(value = ["status"])]
)
data class TransferQueueEntity(
    @PrimaryKey val taskId: String,
    val direction: String,
    val fileId: String?,
    val localUri: String,
    val targetFolderId: String,
    val status: String,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val retryCount: Int,
    val s3MultipartUploadId: String?,
    val partCheckpoints: String?,
    val lastError: String?,
    val createdAt: Long,
    @ColumnInfo(defaultValue = "") val displayName: String = "",
    @ColumnInfo(defaultValue = "") val mimeType: String = ""
)

@Entity(
    tableName = "usage_ledger",
    indices = [Index(value = ["timestamp"])]
)
data class UsageLedgerEntity(
    @PrimaryKey val eventId: String,
    val timestamp: Long,
    val opType: String,
    val opClass: String,
    val bytesUp: Long,
    val bytesDown: Long,
    val sourceTag: String
)

@Entity(tableName = "pending_journal_ops")
data class PendingJournalOpEntity(
    @PrimaryKey val opId: String,
    val entityType: String,
    val entityId: String,
    val payloadJson: String,
    val createdAt: Long
)

@Entity(tableName = "sync_watermarks")
data class SyncWatermarkEntity(
    @PrimaryKey val deviceId: String,
    val lastAppliedSeq: Long,
    val lastSnapshotId: String?,
    val lastSyncedAt: Long
)

@Entity(tableName = "devices")
data class DeviceProfileEntity(
    @PrimaryKey val deviceId: String,
    val friendlyName: String,
    val appVersion: String,
    val lastSyncEpochMs: Long,
    val totalClassAOps: Long,
    val totalClassBOps: Long,
    val totalBytesUp: Long,
    val totalBytesDown: Long,
    @ColumnInfo(defaultValue = "'Android'") val platform: String = "Android",
    @ColumnInfo(defaultValue = "0") val firstConnectedAt: Long = 0L
)

fun FolderEntity.toDomain(): VaultFolder = VaultFolder(
    folderId = folderId,
    parentId = parentId,
    name = name,
    isMainRoot = isMainRoot,
    createdAtEpochMs = createdAt,
    updatedAtEpochMs = updatedAt,
    isDeleted = isDeleted,
    modifiedByDeviceId = modifiedByDeviceId
)

fun VaultFolder.toEntity(): FolderEntity = FolderEntity(
    folderId = folderId,
    parentId = parentId,
    name = name,
    isMainRoot = isMainRoot,
    createdAt = createdAtEpochMs,
    updatedAt = updatedAtEpochMs,
    isDeleted = isDeleted,
    modifiedByDeviceId = modifiedByDeviceId
)

fun FileEntity.toDomain(): VaultFile = VaultFile(
    fileId = fileId,
    folderId = folderId,
    blobId = blobId,
    encryptedDekBase64 = encryptedDek,
    displayName = displayName,
    mimeType = mimeType,
    plainSizeBytes = plainSizeBytes,
    encryptedSizeBytes = encryptedSizeBytes,
    chunkSizeBytes = chunkSize,
    contentHashHex = contentHash,
    originalCreatedAtEpochMs = originalCreatedAt,
    updatedAtEpochMs = updatedAt,
    isDeleted = isDeleted,
    localUri = localUri,
    localPresenceState = LocalPresenceState.valueOf(localPresenceState),
    localLastCheckedAtEpochMs = localLastCheckedAt,
    hasThumbnail = hasThumbnail,
    thumbEncryptedSizeBytes = thumbEncryptedSizeBytes
)

fun VaultFile.toEntity(modifiedByDeviceId: String = ""): FileEntity = FileEntity(
    fileId = fileId,
    folderId = folderId,
    blobId = blobId,
    encryptedDek = encryptedDekBase64,
    displayName = displayName,
    mimeType = mimeType,
    plainSizeBytes = plainSizeBytes,
    encryptedSizeBytes = encryptedSizeBytes,
    chunkSize = chunkSizeBytes,
    contentHash = contentHashHex,
    originalCreatedAt = originalCreatedAtEpochMs,
    updatedAt = updatedAtEpochMs,
    isDeleted = isDeleted,
    modifiedByDeviceId = modifiedByDeviceId,
    localUri = localUri,
    localPresenceState = localPresenceState.name,
    localLastCheckedAt = localLastCheckedAtEpochMs,
    hasThumbnail = hasThumbnail,
    thumbEncryptedSizeBytes = thumbEncryptedSizeBytes
)

fun BackupRuleEntity.toDomain(): BackupRule = BackupRule(
    ruleId = ruleId,
    sourceType = BackupSourceType.valueOf(sourceType),
    sourceIdentifier = sourceIdentifier,
    sourceLabel = sourceLabel,
    targetFolderId = targetFolderId,
    enabled = enabled,
    includeVideos = includeVideos,
    createdAtEpochMs = createdAt,
    lastScanCursor = lastScanCursor
)

fun BackupRule.toEntity(): BackupRuleEntity = BackupRuleEntity(
    ruleId = ruleId,
    sourceType = sourceType.name,
    sourceIdentifier = sourceIdentifier,
    sourceLabel = sourceLabel,
    targetFolderId = targetFolderId,
    enabled = enabled,
    includeVideos = includeVideos,
    createdAt = createdAtEpochMs,
    lastScanCursor = lastScanCursor
)

fun TransferQueueEntity.toDomain(): TransferTask {
    val resolvedName = displayName.ifBlank {
        extractCheckpointField(partCheckpoints, "displayName")
            ?: localUri.substringAfterLast('/').substringAfterLast(':').ifBlank { "" }
    }
    val resolvedMime = mimeType.ifBlank {
        extractCheckpointField(partCheckpoints, "mimeType").orEmpty()
    }
    return TransferTask(
        taskId = taskId,
        direction = TransferDirection.valueOf(direction),
        fileId = fileId,
        localUri = localUri,
        targetFolderId = targetFolderId,
        status = TransferStatus.valueOf(status),
        bytesTransferred = bytesTransferred,
        totalBytes = totalBytes,
        retryCount = retryCount,
        s3MultipartUploadId = s3MultipartUploadId,
        partCheckpointsJson = partCheckpoints,
        lastError = lastError,
        createdAtEpochMs = createdAt,
        displayName = resolvedName,
        mimeType = resolvedMime
    )
}

fun TransferTask.toEntity(): TransferQueueEntity = TransferQueueEntity(
    taskId = taskId,
    direction = direction.name,
    fileId = fileId,
    localUri = localUri,
    targetFolderId = targetFolderId,
    status = status.name,
    bytesTransferred = bytesTransferred,
    totalBytes = totalBytes,
    retryCount = retryCount,
    s3MultipartUploadId = s3MultipartUploadId,
    partCheckpoints = partCheckpointsJson,
    lastError = lastError,
    createdAt = createdAtEpochMs,
    displayName = displayName,
    mimeType = mimeType
)

private val checkpointJsonParser = Json { ignoreUnknownKeys = true }

private fun extractCheckpointField(rawJson: String?, field: String): String? {
    if (rawJson.isNullOrBlank()) return null
    return runCatching {
        checkpointJsonParser.parseToJsonElement(rawJson)
            .jsonObject[field]
            ?.jsonPrimitive
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()
}

fun UsageLedgerEntity.toDomain(): UsageLedgerEvent = UsageLedgerEvent(
    eventId = eventId,
    timestampEpochMs = timestamp,
    opType = StorageOpType.valueOf(opType),
    opClass = OperationClass.valueOf(opClass),
    bytesUp = bytesUp,
    bytesDown = bytesDown,
    sourceTag = sourceTag
)

fun UsageLedgerEvent.toEntity(): UsageLedgerEntity = UsageLedgerEntity(
    eventId = eventId,
    timestamp = timestampEpochMs,
    opType = opType.name,
    opClass = opClass.name,
    bytesUp = bytesUp,
    bytesDown = bytesDown,
    sourceTag = sourceTag
)

fun DeviceProfileEntity.toDomain(): DeviceProfile = DeviceProfile(
    deviceId = deviceId,
    friendlyName = friendlyName,
    appVersion = appVersion,
    lastSyncEpochMs = lastSyncEpochMs,
    totalClassAOps = totalClassAOps,
    totalClassBOps = totalClassBOps,
    totalBytesUp = totalBytesUp,
    totalBytesDown = totalBytesDown,
    platform = platform,
    firstConnectedAtEpochMs = firstConnectedAt
)

fun DeviceProfile.toEntity(): DeviceProfileEntity = DeviceProfileEntity(
    deviceId = deviceId,
    friendlyName = friendlyName,
    appVersion = appVersion,
    lastSyncEpochMs = lastSyncEpochMs,
    totalClassAOps = totalClassAOps,
    totalClassBOps = totalClassBOps,
    totalBytesUp = totalBytesUp,
    totalBytesDown = totalBytesDown,
    platform = platform,
    firstConnectedAt = firstConnectedAtEpochMs
)
