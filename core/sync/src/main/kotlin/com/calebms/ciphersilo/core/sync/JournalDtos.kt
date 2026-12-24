package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.database.StoredFileRecord
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class JournalBatchDto(
    val version: Int = 1,
    val deviceId: String,
    val seq: Long,
    val createdAtEpochMs: Long,
    val ops: List<JournalOpDto>
)

@Serializable
sealed interface JournalOpDto {
    val entityId: String
    val updatedAtEpochMs: Long
    val modifiedByDeviceId: String
    val isDeleted: Boolean

    @Serializable
    @SerialName("folder")
    data class UpsertFolder(
        override val entityId: String,
        val parentId: String?,
        val name: String,
        val isMainRoot: Boolean,
        val createdAtEpochMs: Long,
        override val updatedAtEpochMs: Long,
        override val isDeleted: Boolean,
        override val modifiedByDeviceId: String,
        val hasThumbnail: Boolean = false,
        val thumbEncryptedSizeBytes: Long? = null
    ) : JournalOpDto

    @Serializable
    @SerialName("file")
    data class UpsertFile(
        override val entityId: String,
        val folderId: String,
        val blobId: String,
        val encryptedDekBase64: String,
        val displayName: String,
        val mimeType: String,
        val plainSizeBytes: Long,
        val encryptedSizeBytes: Long,
        val chunkSizeBytes: Int,
        val contentHashHex: String,
        val originalCreatedAtEpochMs: Long,
        override val updatedAtEpochMs: Long,
        override val isDeleted: Boolean,
        override val modifiedByDeviceId: String,
        val hasThumbnail: Boolean = false,
        val thumbEncryptedSizeBytes: Long? = null
    ) : JournalOpDto
}

@Serializable
data class VaultSnapshotDto(
    val version: Int = 1,
    val snapshotId: String,
    val createdAtEpochMs: Long,
    val createdByDeviceId: String,
    val watermarks: Map<String, Long>,
    val folders: List<JournalOpDto.UpsertFolder>,
    val files: List<JournalOpDto.UpsertFile>
)

@Serializable
data class DeviceProfileDto(
    val deviceId: String,
    val friendlyName: String,
    val appVersion: String,
    val lastSyncEpochMs: Long,
    val totalClassAOps: Long = 0L,
    val totalClassBOps: Long = 0L,
    val totalBytesUp: Long = 0L,
    val totalBytesDown: Long = 0L,
    val platform: String = "Android",
    val firstConnectedAtEpochMs: Long = 0L
)

fun VaultFolder.toJournalOp(): JournalOpDto.UpsertFolder = JournalOpDto.UpsertFolder(
    entityId = folderId,
    parentId = parentId,
    name = name,
    isMainRoot = isMainRoot,
    createdAtEpochMs = createdAtEpochMs,
    updatedAtEpochMs = updatedAtEpochMs,
    isDeleted = isDeleted,
    modifiedByDeviceId = modifiedByDeviceId
)

fun JournalOpDto.UpsertFolder.toDomain(): VaultFolder = VaultFolder(
    folderId = entityId,
    parentId = parentId,
    name = name,
    isMainRoot = isMainRoot,
    createdAtEpochMs = createdAtEpochMs,
    updatedAtEpochMs = updatedAtEpochMs,
    isDeleted = isDeleted,
    modifiedByDeviceId = modifiedByDeviceId
)

fun StoredFileRecord.toJournalOp(): JournalOpDto.UpsertFile = JournalOpDto.UpsertFile(
    entityId = file.fileId,
    folderId = file.folderId,
    blobId = file.blobId,
    encryptedDekBase64 = file.encryptedDekBase64,
    displayName = file.displayName,
    mimeType = file.mimeType,
    plainSizeBytes = file.plainSizeBytes,
    encryptedSizeBytes = file.encryptedSizeBytes,
    chunkSizeBytes = file.chunkSizeBytes,
    contentHashHex = file.contentHashHex,
    originalCreatedAtEpochMs = file.originalCreatedAtEpochMs,
    updatedAtEpochMs = file.updatedAtEpochMs,
    isDeleted = file.isDeleted,
    modifiedByDeviceId = modifiedByDeviceId,
    hasThumbnail = file.hasThumbnail,
    thumbEncryptedSizeBytes = file.thumbEncryptedSizeBytes
)

fun JournalOpDto.UpsertFile.toStoredRecord(): StoredFileRecord = StoredFileRecord(
    file = VaultFile(
        fileId = entityId,
        folderId = folderId,
        blobId = blobId,
        encryptedDekBase64 = encryptedDekBase64,
        displayName = displayName,
        mimeType = mimeType,
        plainSizeBytes = plainSizeBytes,
        encryptedSizeBytes = encryptedSizeBytes,
        chunkSizeBytes = chunkSizeBytes,
        contentHashHex = contentHashHex,
        originalCreatedAtEpochMs = originalCreatedAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        isDeleted = isDeleted,
        localUri = null,
        localPresenceState = LocalPresenceState.CLOUD_ONLY,
        localLastCheckedAtEpochMs = null,
        hasThumbnail = hasThumbnail,
        thumbEncryptedSizeBytes = thumbEncryptedSizeBytes
    ),
    modifiedByDeviceId = modifiedByDeviceId
)

fun DeviceProfile.toDto(): DeviceProfileDto = DeviceProfileDto(
    deviceId = deviceId,
    friendlyName = friendlyName,
    appVersion = appVersion,
    lastSyncEpochMs = lastSyncEpochMs,
    totalClassAOps = totalClassAOps,
    totalClassBOps = totalClassBOps,
    totalBytesUp = totalBytesUp,
    totalBytesDown = totalBytesDown,
    platform = platform,
    firstConnectedAtEpochMs = firstConnectedAtEpochMs
)

fun DeviceProfileDto.toDomain(): DeviceProfile = DeviceProfile(
    deviceId = deviceId,
    friendlyName = friendlyName,
    appVersion = appVersion,
    lastSyncEpochMs = lastSyncEpochMs,
    totalClassAOps = totalClassAOps,
    totalClassBOps = totalClassBOps,
    totalBytesUp = totalBytesUp,
    totalBytesDown = totalBytesDown,
    platform = platform,
    firstConnectedAtEpochMs = firstConnectedAtEpochMs
)
