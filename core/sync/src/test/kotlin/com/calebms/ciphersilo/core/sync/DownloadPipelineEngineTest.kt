package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.crypto.CipherSiloCryptoEngine
import com.calebms.ciphersilo.core.database.StoredFileRecord
import com.calebms.ciphersilo.core.model.ByteRange
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CompletedPart
import com.calebms.ciphersilo.core.model.ConnectionProbeResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.ObjectListPage
import com.calebms.ciphersilo.core.model.ObjectMetadata
import com.calebms.ciphersilo.core.model.StorageProvider
import com.calebms.ciphersilo.core.model.TransferDirection
import com.calebms.ciphersilo.core.model.TransferStatus
import com.calebms.ciphersilo.core.model.TransferTask
import com.calebms.ciphersilo.core.model.VaultFile
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

class DownloadPipelineEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val crypto = CipherSiloCryptoEngine(TestSodiumPrimitives())

    private class FakeObjectStorage(private val objects: MutableMap<String, ByteArray>) : StorageProvider {
        override suspend fun probeBucket(): CipherSiloResult<ConnectionProbeResult> = error("unused")
        override suspend fun headObject(key: String): CipherSiloResult<ObjectMetadata?> = error("unused")
        override suspend fun listObjects(prefix: String, maxKeys: Int, continuationToken: String?): CipherSiloResult<ObjectListPage> = error("unused")
        override suspend fun getObject(key: String): CipherSiloResult<InputStream> {
            val bytes = objects[key] ?: return CipherSiloResult.Failure(CipherSiloError.StorageError.ObjectNotFound(key))
            return CipherSiloResult.Success(ByteArrayInputStream(bytes))
        }
        override suspend fun getObjectRange(key: String, range: ByteRange): CipherSiloResult<InputStream> = error("unused")
        override suspend fun putObject(key: String, contentLength: Long, contentType: String, bodyProvider: () -> InputStream): CipherSiloResult<ObjectMetadata> = error("unused")
        override suspend fun initiateMultipartUpload(key: String, contentType: String): CipherSiloResult<String> = error("unused")
        override suspend fun uploadPart(key: String, uploadId: String, partNumber: Int, contentLength: Long, bodyProvider: () -> InputStream): CipherSiloResult<CompletedPart> = error("unused")
        override suspend fun completeMultipartUpload(key: String, uploadId: String, parts: List<CompletedPart>): CipherSiloResult<ObjectMetadata> = error("unused")
        override suspend fun abortMultipartUpload(key: String, uploadId: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun deleteObject(key: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun deleteObjects(keys: List<String>): CipherSiloResult<List<String>> = error("unused")
    }

    @Test
    fun drainsDownloadQueueUpdatesPresenceCleansTempAndRejectsTamperedCiphertext() = runTest {
        val store = InMemoryVaultLocalStore()
        val tempDir = File(tempFolder.root, "download_tmp")
        val exported = mutableListOf<Pair<String, ByteArray>>()
        val savedNames = mutableListOf<String>()
        val objects = mutableMapOf<String, ByteArray>()

        crypto.generateMasterKey().use { mk ->
            // 1. Valid encrypted file
            val okPlain = "decrypted-photo-content-123456".encodeToByteArray()
            val okBlobId = crypto.generateBlobId()
            val okDek = crypto.generateFileDek()
            val (okWrapped, okMeta) = okDek.use { dek ->
                val out = ByteArrayOutputStream()
                val meta = (crypto.encryptBlobStream(okBlobId, dek, ByteArrayInputStream(okPlain), out)
                    as CipherSiloResult.Success).value
                objects[CryptoConstants.blobObjectKey(okBlobId)] = out.toByteArray()
                val wrap = (crypto.wrapFileDek(mk, "f-ok", okBlobId, dek) as CipherSiloResult.Success).value
                wrap to meta
            }
            store.upsertFileRecord(
                StoredFileRecord(
                    VaultFile(
                        "f-ok", "main-root", okBlobId, okWrapped, "sunset.jpg", "image/jpeg",
                        okMeta.plainSizeBytes, okMeta.encryptedSizeBytes, 4_194_304, okMeta.blake3HashHex,
                        1L, 1L, false, null, LocalPresenceState.CLOUD_ONLY, null
                    ),
                    "d"
                )
            )

            // 2. Tampered encrypted file
            val badPlain = "should-never-be-exported".encodeToByteArray()
            val badBlobId = crypto.generateBlobId()
            val badDek = crypto.generateFileDek()
            val (badWrapped, badMeta) = badDek.use { dek ->
                val out = ByteArrayOutputStream()
                val meta = (crypto.encryptBlobStream(badBlobId, dek, ByteArrayInputStream(badPlain), out)
                    as CipherSiloResult.Success).value
                val corrupted = out.toByteArray().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
                objects[CryptoConstants.blobObjectKey(badBlobId)] = corrupted
                val wrap = (crypto.wrapFileDek(mk, "f-bad", badBlobId, dek) as CipherSiloResult.Success).value
                wrap to meta
            }
            store.upsertFileRecord(
                StoredFileRecord(
                    VaultFile(
                        "f-bad", "main-root", badBlobId, badWrapped, "corrupt.jpg", "image/jpeg",
                        badMeta.plainSizeBytes, badMeta.encryptedSizeBytes, 4_194_304, badMeta.blake3HashHex,
                        1L, 1L, false, null, LocalPresenceState.CLOUD_ONLY, null
                    ),
                    "d"
                )
            )

            // Enqueue both downloads (zero enabled backup rules, independent of syncPaused).
            store.upsertTransferTask(
                TransferTask("t-ok", TransferDirection.DOWNLOAD, "f-ok", "", "main-root", TransferStatus.QUEUED, 0L, okMeta.plainSizeBytes, 0, createdAtEpochMs = 1L, displayName = "sunset.jpg", mimeType = "image/jpeg")
            )
            store.upsertTransferTask(
                TransferTask("t-bad", TransferDirection.DOWNLOAD, "f-bad", "", "main-root", TransferStatus.QUEUED, 0L, badMeta.plainSizeBytes, 0, createdAtEpochMs = 2L, displayName = "corrupt.jpg", mimeType = "image/jpeg")
            )

            val pipeline = DownloadPipelineEngine(
                storage = FakeObjectStorage(objects),
                crypto = crypto,
                localStore = store,
                tempDir = tempDir,
                exporter = LocalFileExporter { tmpFile, displayName, _ ->
                    exported.add(displayName to tmpFile.readBytes())
                    "content://exported/$displayName"
                },
                masterKeyProvider = { mk },
                onFileSaved = { savedNames.add(it) }
            )

            val drained = (pipeline.drainDownloadQueue() as CipherSiloResult.Success).value
            assertEquals(1, drained)

            // Valid file completed, exported cleanly, Room flipped to LOCAL_AND_BACKED_UP.
            assertEquals(listOf("sunset.jpg"), savedNames)
            assertEquals(1, exported.size)
            assertArrayEquals(okPlain, exported.single().second)
            val fOk = store.getFileRecordById("f-ok")!!.file
            assertEquals(LocalPresenceState.LOCAL_AND_BACKED_UP, fOk.localPresenceState)
            assertEquals("content://exported/sunset.jpg", fOk.localUri)
            assertEquals(TransferStatus.COMPLETED, store.getTransferTask("t-ok")!!.status)

            // Tampered file FAILED with clear lastError and NEVER exported!
            val badTask = store.getTransferTask("t-bad")!!
            assertEquals(TransferStatus.FAILED, badTask.status)
            assertNotNull(badTask.lastError)
            assertEquals(LocalPresenceState.CLOUD_ONLY, store.getFileRecordById("f-bad")!!.file.localPresenceState)

            // Zero leftover .tmp files.
            assertTrue(tempDir.listFiles().isNullOrEmpty())

            // Pause / resume / cancel semantics
            store.upsertTransferTask(
                TransferTask("t-ctrl", TransferDirection.DOWNLOAD, "f-bad", "", "main-root", TransferStatus.QUEUED, 0L, 10L, 0, createdAtEpochMs = 3L)
            )
            pipeline.pauseDownload("t-ctrl")
            assertEquals(TransferStatus.PAUSED, store.getTransferTask("t-ctrl")!!.status)
            pipeline.resumeDownload("t-ctrl")
            assertEquals(TransferStatus.QUEUED, store.getTransferTask("t-ctrl")!!.status)
            pipeline.cancelDownload("t-ctrl")
            assertEquals(TransferStatus.CANCELLED, store.getTransferTask("t-ctrl")!!.status)
            assertFalse(File(tempDir, "t-ctrl.tmp").exists())
        }
    }
}
