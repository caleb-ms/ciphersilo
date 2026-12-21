package com.calebms.ciphersilo.core.database

import org.junit.Assert.assertEquals
import org.junit.Test

class TransferQueueMappingTest {

    @Test
    fun v1RowWithBlankDisplayNameExtractsMetadataFromCheckpointJson() {
        val entity = TransferQueueEntity(
            taskId = "legacy-task-1",
            direction = "UPLOAD",
            fileId = "file-1",
            localUri = "content://media/external/images/media/42",
            targetFolderId = "main-root",
            status = "QUEUED",
            bytesTransferred = 0L,
            totalBytes = 4_194_304L,
            retryCount = 0,
            s3MultipartUploadId = null,
            partCheckpoints = """{"blobId":"abc","displayName":"IMG_20261221_140211.jpg","mimeType":"image/jpeg"}""",
            lastError = null,
            createdAt = 100L,
            displayName = "",
            mimeType = ""
        )

        val domain = entity.toDomain()
        assertEquals("IMG_20261221_140211.jpg", domain.displayName)
        assertEquals("image/jpeg", domain.mimeType)
    }

    @Test
    fun explicitColumnsTakePrecedenceOverCheckpointJson() {
        val entity = TransferQueueEntity(
            taskId = "task-2",
            direction = "UPLOAD",
            fileId = "file-2",
            localUri = "content://media/external/images/media/43",
            targetFolderId = "main-root",
            status = "RUNNING",
            bytesTransferred = 1024L,
            totalBytes = 2048L,
            retryCount = 0,
            s3MultipartUploadId = null,
            partCheckpoints = """{"displayName":"old.jpg","mimeType":"image/png"}""",
            lastError = null,
            createdAt = 200L,
            displayName = "new.jpg",
            mimeType = "image/jpeg"
        )

        val domain = entity.toDomain()
        assertEquals("new.jpg", domain.displayName)
        assertEquals("image/jpeg", domain.mimeType)
    }
}
