package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.model.ByteRange
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CompletedPart
import com.calebms.ciphersilo.core.model.ConnectionProbeResult
import com.calebms.ciphersilo.core.model.ObjectListPage
import com.calebms.ciphersilo.core.model.ObjectMetadata
import com.calebms.ciphersilo.core.model.StorageProvider
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

class InMemoryStorageProvider : StorageProvider {
    val objects = ConcurrentHashMap<String, ByteArray>()
    val getHistory = mutableListOf<String>()

    override suspend fun probeBucket(): CipherSiloResult<ConnectionProbeResult> =
        CipherSiloResult.Success(
            ConnectionProbeResult(
                bucketReachable = true,
                existingVaultDetected = objects.containsKey("vault.json")
            )
        )

    override suspend fun headObject(key: String): CipherSiloResult<ObjectMetadata?> {
        val bytes = objects[key] ?: return CipherSiloResult.Success(null)
        return CipherSiloResult.Success(ObjectMetadata(key, bytes.size.toLong(), etag = "etag-${bytes.size}"))
    }

    override suspend fun listObjects(
        prefix: String,
        maxKeys: Int,
        continuationToken: String?
    ): CipherSiloResult<ObjectListPage> {
        val keys = objects.keys.filter { it.startsWith(prefix) }.sorted()
        val start = continuationToken?.toIntOrNull() ?: 0
        val end = minOf(start + maxKeys, keys.size)
        val slice = keys.subList(start, end).map { k ->
            ObjectMetadata(k, objects[k]!!.size.toLong(), etag = "etag-${objects[k]!!.size}")
        }
        val truncated = end < keys.size
        return CipherSiloResult.Success(
            ObjectListPage(
                objects = slice,
                nextContinuationToken = if (truncated) end.toString() else null,
                isTruncated = truncated
            )
        )
    }

    override suspend fun getObject(key: String): CipherSiloResult<InputStream> {
        getHistory.add(key)
        val bytes = objects[key] ?: return CipherSiloResult.Failure(CipherSiloError.StorageError.ObjectNotFound(key))
        return CipherSiloResult.Success(ByteArrayInputStream(bytes))
    }

    override suspend fun getObjectRange(key: String, range: ByteRange): CipherSiloResult<InputStream> {
        getHistory.add(key)
        val bytes = objects[key] ?: return CipherSiloResult.Failure(CipherSiloError.StorageError.ObjectNotFound(key))
        val slice = bytes.copyOfRange(range.startInclusive.toInt(), range.endInclusive.toInt() + 1)
        return CipherSiloResult.Success(ByteArrayInputStream(slice))
    }

    override suspend fun putObject(
        key: String,
        contentLength: Long,
        contentType: String,
        bodyProvider: () -> InputStream
    ): CipherSiloResult<ObjectMetadata> {
        val bytes = bodyProvider().use { it.readBytes() }
        objects[key] = bytes
        return CipherSiloResult.Success(ObjectMetadata(key, bytes.size.toLong(), etag = "etag-${bytes.size}"))
    }

    override suspend fun initiateMultipartUpload(key: String, contentType: String): CipherSiloResult<String> =
        CipherSiloResult.Success("upload-$key")

    override suspend fun uploadPart(
        key: String,
        uploadId: String,
        partNumber: Int,
        contentLength: Long,
        bodyProvider: () -> InputStream
    ): CipherSiloResult<CompletedPart> =
        CipherSiloResult.Success(CompletedPart(partNumber, "etag-$partNumber"))

    override suspend fun completeMultipartUpload(
        key: String,
        uploadId: String,
        parts: List<CompletedPart>
    ): CipherSiloResult<ObjectMetadata> =
        CipherSiloResult.Success(ObjectMetadata(key, 0L, etag = "complete"))

    override suspend fun abortMultipartUpload(key: String, uploadId: String): CipherSiloResult<Unit> =
        CipherSiloResult.Success(Unit)

    override suspend fun deleteObject(key: String): CipherSiloResult<Unit> {
        objects.remove(key)
        return CipherSiloResult.Success(Unit)
    }

    override suspend fun deleteObjects(keys: List<String>): CipherSiloResult<List<String>> {
        keys.forEach { objects.remove(it) }
        return CipherSiloResult.Success(keys)
    }
}
