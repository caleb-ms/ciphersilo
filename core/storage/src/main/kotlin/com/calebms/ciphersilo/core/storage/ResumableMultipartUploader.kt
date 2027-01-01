package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CompletedPart
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.ObjectMetadata
import com.calebms.ciphersilo.core.model.StorageProvider
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Resumable multipart upload state persisted in `transfer_queue` between worker restarts.
 */
data class MultipartCheckpoint(
    val uploadId: String,
    val completedParts: Map<Int, String>
)

interface MultipartCheckpointListener {
    suspend fun onUploadInitiated(uploadId: String)
    suspend fun onPartUploaded(partNumber: Int, etag: String)
}

/**
 * Streams `CSL1` encrypted blobs using:
 * - Single `PUT` when `totalEncryptedSize <= 8,388,672` bytes (header + <= 2 encrypted chunks).
 * - Resumable ~`8 MiB` multipart parts when larger, preventing `EntityTooSmall` (`>= 5 MiB`).
 *
 * Peak memory is a single reusable `8,388,672`-byte buffer (~8 MiB).
 */
class ResumableMultipartUploader {

    suspend fun uploadEncryptedBlob(
        storage: StorageProvider,
        key: String,
        totalEncryptedSize: Long,
        encryptedStream: InputStream,
        existingCheckpoint: MultipartCheckpoint? = null,
        listener: MultipartCheckpointListener? = null
    ): CipherSiloResult<ObjectMetadata> {
        if (CryptoConstants.shouldUseSinglePut(totalEncryptedSize)) {
            val singleSize = totalEncryptedSize.toInt()
            val singleBuffer = ByteArray(singleSize)
            return try {
                val readCount = readFully(encryptedStream, singleBuffer, singleSize)
                if (readCount.toLong() != totalEncryptedSize) {
                    return CipherSiloResult.Failure(
                        CipherSiloError.StorageError.IoFailure(
                            "Encrypted stream ended early for single PUT (expected $totalEncryptedSize, got $readCount)"
                        )
                    )
                }
                storage.putObject(
                    key = key,
                    contentLength = totalEncryptedSize,
                    bodyProvider = { ByteArrayInputStream(singleBuffer, 0, readCount) }
                )
            } finally {
                singleBuffer.fill(0)
            }
        }
        if (!storage.supportsMultipartUploads) {
            return storage.putObject(
                key = key,
                contentLength = totalEncryptedSize,
                bodyProvider = { encryptedStream }
            )
        }

        val partSizes = computePartSizes(totalEncryptedSize)
        val completed = existingCheckpoint?.completedParts?.toMutableMap() ?: mutableMapOf()
        val uploadId = if (existingCheckpoint != null) {
            existingCheckpoint.uploadId
        } else {
            when (val init = storage.initiateMultipartUpload(key)) {
                is CipherSiloResult.Success -> {
                    listener?.onUploadInitiated(init.value)
                    init.value
                }
                is CipherSiloResult.Failure -> return init
            }
        }

        val reusableBuffer = ByteArray(FIRST_PART_MAX_BYTES)
        try {
            for ((index, partSize) in partSizes.withIndex()) {
                val partNumber = index + 1
                if (completed.containsKey(partNumber)) {
                    skipFully(encryptedStream, partSize)
                    continue
                }

                val readCount = readFully(encryptedStream, reusableBuffer, partSize.toInt())
                if (readCount.toLong() != partSize) {
                    return CipherSiloResult.Failure(
                        CipherSiloError.StorageError.IoFailure(
                            "Encrypted stream ended early while reading part $partNumber (expected $partSize, got $readCount)"
                        )
                    )
                }

                val uploadResult = storage.uploadPart(
                    key = key,
                    uploadId = uploadId,
                    partNumber = partNumber,
                    contentLength = partSize,
                    bodyProvider = { ByteArrayInputStream(reusableBuffer, 0, readCount) }
                )
                when (uploadResult) {
                    is CipherSiloResult.Success -> {
                        completed[partNumber] = uploadResult.value.etag
                        listener?.onPartUploaded(partNumber, uploadResult.value.etag)
                    }
                    is CipherSiloResult.Failure -> return uploadResult
                }
            }

            val orderedParts = completed.entries
                .sortedBy { it.key }
                .map { CompletedPart(partNumber = it.key, etag = it.value) }
            return storage.completeMultipartUpload(key, uploadId, orderedParts)
        } finally {
            reusableBuffer.fill(0)
        }
    }

    /**
     * Computes deterministic part sizes guaranteeing every non-final part is `>= 5 MiB`:
     * - Part 1: header (32 B) + 2 encrypted chunks (`8,388,672` B)
     * - Subsequent parts: 2 encrypted chunks (`8,388,640` B), final part holds remainder
     */
    fun computePartSizes(totalEncryptedSize: Long): List<Long> {
        require(totalEncryptedSize > CryptoConstants.SINGLE_PUT_MAX_ENCRYPTED_BYTES) {
            "Use single PUT for blobs <= ${CryptoConstants.SINGLE_PUT_MAX_ENCRYPTED_BYTES} bytes"
        }
        val sizes = mutableListOf<Long>()
        val firstSize = minOf(FIRST_PART_MAX_BYTES.toLong(), totalEncryptedSize)
        sizes.add(firstSize)
        var remaining = totalEncryptedSize - firstSize
        while (remaining > 0L) {
            val next = minOf(NEXT_PART_MAX_BYTES.toLong(), remaining)
            sizes.add(next)
            remaining -= next
        }
        return sizes
    }

    private fun readFully(input: InputStream, dest: ByteArray, targetBytes: Int): Int {
        var total = 0
        while (total < targetBytes) {
            val read = input.read(dest, total, targetBytes - total)
            if (read == -1) break
            total += read
        }
        return total
    }

    private fun skipFully(input: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val scratch = ByteArray(64 * 1024)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = input.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
                if (read == -1) break
                remaining -= read.toLong()
            }
        }
    }

    companion object {
        val FIRST_PART_MAX_BYTES: Int = CryptoConstants.SINGLE_PUT_MAX_ENCRYPTED_BYTES.toInt()
        val NEXT_PART_MAX_BYTES: Int =
            CryptoConstants.MULTIPART_CHUNKS_PER_PART * CryptoConstants.ENCRYPTED_CHUNK_STRIDE_BYTES
    }
}
