package com.calebms.ciphersilo.core.model

/**
 * Non-secret metadata parsed from `vault.json`.
 */
data class VaultEnvelopeSummary(
    val version: Int,
    val vaultId: String,
    val cipherSuite: String,
    val chunkSizeBytes: Int,
    val createdAtEpochMs: Long,
    val kdfAlgorithm: String,
    val argon2OpsLimit: Long,
    val argon2MemLimitBytes: Long,
    val argon2Parallelism: Int
)

enum class LocalPresenceState {
    LOCAL_AND_BACKED_UP,
    CLOUD_ONLY,
    PENDING_UPLOAD,
    CONFLICT
}

data class VaultFolder(
    val folderId: String,
    val parentId: String?,
    val name: String,
    val isMainRoot: Boolean,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val isDeleted: Boolean,
    val modifiedByDeviceId: String
)

data class VaultFile(
    val fileId: String,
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
    val updatedAtEpochMs: Long,
    val isDeleted: Boolean,
    val localUri: String?,
    val localPresenceState: LocalPresenceState,
    val localLastCheckedAtEpochMs: Long?,
    val hasThumbnail: Boolean = false,
    val thumbEncryptedSizeBytes: Long? = null
)

data class FolderDeletionSummary(
    val folderId: String,
    val folderName: String,
    val nestedFolderCount: Int,
    val fileCount: Int,
    val totalPlainSizeBytes: Long
)

data class DeviceProfile(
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
