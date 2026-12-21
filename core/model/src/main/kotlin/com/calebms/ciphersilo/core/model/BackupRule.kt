package com.calebms.ciphersilo.core.model

enum class BackupSourceType {
    MEDIASTORE_BUCKET,
    SAF_TREE,
    FS_PATH
}

data class BackupRule(
    val ruleId: String,
    val sourceType: BackupSourceType,
    val sourceIdentifier: String,
    val sourceLabel: String,
    val targetFolderId: String,
    val enabled: Boolean,
    val includeVideos: Boolean,
    val createdAtEpochMs: Long,
    val lastScanCursor: String? = null
)

enum class NetworkConstraint {
    WIFI_ONLY,
    WIFI_AND_MOBILE
}

data class SyncPreferences(
    val networkConstraint: NetworkConstraint = NetworkConstraint.WIFI_ONLY,
    val requireCharging: Boolean = false,
    val periodicIntervalMinutes: Long? = 360L,
    val biometricLockEnabled: Boolean = false
)
