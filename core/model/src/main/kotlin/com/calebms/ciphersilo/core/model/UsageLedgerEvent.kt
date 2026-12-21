package com.calebms.ciphersilo.core.model

enum class OperationClass {
    CLASS_A,
    CLASS_B,
    FREE
}

enum class StorageOpType {
    HEAD_OBJECT,
    GET_OBJECT,
    GET_RANGE,
    LIST_OBJECTS_V2,
    PUT_OBJECT,
    INIT_MULTIPART,
    UPLOAD_PART,
    COMPLETE_MULTIPART,
    ABORT_MULTIPART,
    DELETE_OBJECT,
    DELETE_OBJECTS_BATCH
}

data class UsageLedgerEvent(
    val eventId: String,
    val timestampEpochMs: Long,
    val opType: StorageOpType,
    val opClass: OperationClass,
    val bytesUp: Long,
    val bytesDown: Long,
    val sourceTag: String
)

enum class UsageTimeframe {
    TODAY,
    LAST_7_DAYS,
    LAST_30_DAYS,
    ALL_TIME
}

data class UsageSummary(
    val timeframe: UsageTimeframe,
    val totalVaultPlainBytes: Long,
    val totalVaultEncryptedBytes: Long,
    val totalFiles: Long,
    val classAOps: Long,
    val classBOps: Long,
    val freeOps: Long,
    val bytesUploaded: Long,
    val bytesDownloaded: Long
)
