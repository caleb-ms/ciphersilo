package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.crypto.CipherSiloCryptoEngine
import com.calebms.ciphersilo.core.database.EncryptedPreferenceStore
import com.calebms.ciphersilo.core.database.LocalKeyCipher
import com.calebms.ciphersilo.core.database.StoredFileRecord
import com.calebms.ciphersilo.core.model.ByteRange
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CompletedPart
import com.calebms.ciphersilo.core.model.ConnectionProbeResult
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.MasterKey
import com.calebms.ciphersilo.core.model.ObjectListPage
import com.calebms.ciphersilo.core.model.ObjectMetadata
import com.calebms.ciphersilo.core.model.StorageProvider
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class VaultMoveAndUndoTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeCipher : LocalKeyCipher {
        private val key = SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")
        private val rng = SecureRandom()
        override fun encrypt(plaintext: ByteArray): ByteArray {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            return iv + cipher.doFinal(plaintext)
        }
        override fun decrypt(ciphertext: ByteArray): ByteArray {
            val iv = ciphertext.copyOfRange(0, 12)
            val body = ciphertext.copyOfRange(12, ciphertext.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            return cipher.doFinal(body)
        }
    }

    private class OfflineStorageProvider : StorageProvider {
        var putCount = 0
        override suspend fun probeBucket(): CipherSiloResult<ConnectionProbeResult> =
            CipherSiloResult.Failure(CipherSiloError.NetworkError.Offline())
        override suspend fun headObject(key: String): CipherSiloResult<ObjectMetadata?> =
            CipherSiloResult.Failure(CipherSiloError.NetworkError.Offline())
        override suspend fun getObject(key: String): CipherSiloResult<InputStream> =
            CipherSiloResult.Failure(CipherSiloError.NetworkError.Offline())
        override suspend fun getObjectRange(key: String, range: ByteRange): CipherSiloResult<InputStream> =
            CipherSiloResult.Failure(CipherSiloError.NetworkError.Offline())
        override suspend fun putObject(key: String, contentLength: Long, contentType: String, bodyProvider: () -> InputStream): CipherSiloResult<ObjectMetadata> {
            putCount++
            return CipherSiloResult.Failure(CipherSiloError.NetworkError.Offline())
        }
        override suspend fun deleteObject(key: String): CipherSiloResult<Unit> =
            CipherSiloResult.Failure(CipherSiloError.NetworkError.Offline())
        override suspend fun deleteObjects(keys: List<String>): CipherSiloResult<List<String>> =
            CipherSiloResult.Failure(CipherSiloError.NetworkError.Offline())
        override suspend fun listObjects(prefix: String, maxKeys: Int, continuationToken: String?): CipherSiloResult<ObjectListPage> =
            CipherSiloResult.Failure(CipherSiloError.NetworkError.Offline())
        override suspend fun initiateMultipartUpload(key: String, contentType: String): CipherSiloResult<String> =
            CipherSiloResult.Failure(CipherSiloError.NetworkError.Offline())
        override suspend fun uploadPart(key: String, uploadId: String, partNumber: Int, contentLength: Long, bodyProvider: () -> InputStream): CipherSiloResult<CompletedPart> =
            CipherSiloResult.Failure(CipherSiloError.NetworkError.Offline())
        override suspend fun completeMultipartUpload(key: String, uploadId: String, parts: List<CompletedPart>): CipherSiloResult<ObjectMetadata> =
            CipherSiloResult.Failure(CipherSiloError.NetworkError.Offline())
        override suspend fun abortMultipartUpload(key: String, uploadId: String): CipherSiloResult<Unit> =
            CipherSiloResult.Failure(CipherSiloError.NetworkError.Offline())
    }

    private fun buildRepo(
        clock: () -> Long,
        storage: OfflineStorageProvider = OfflineStorageProvider()
    ): Triple<DefaultVaultRepository, InMemoryVaultLocalStore, OfflineStorageProvider> {
        val localStore = InMemoryVaultLocalStore()
        val crypto = CipherSiloCryptoEngine(TestSodiumPrimitives())
        val secretStore = EncryptedPreferenceStore(File(tempFolder.newFolder(), "s.enc"), FakeCipher())
        val deviceId = secretStore.getOrCreateDeviceId()
        val pipeline = BackupPipelineEngine(
            storage = storage,
            crypto = crypto,
            localStore = localStore,
            mediaSource = object : LocalMediaSource {
                override suspend fun scanRule(rule: com.calebms.ciphersilo.core.model.BackupRule) = emptyList<LocalMediaCandidate>()
                override suspend fun exists(localUri: String) = false
                override fun openInputStream(localUri: String): InputStream = error("unused")
            },
            localDeviceId = deviceId,
            deviceFriendlyName = "Test Phone"
        )
        val repo = DefaultVaultRepository(
            storage = storage,
            crypto = crypto,
            localStore = localStore,
            secretStore = secretStore,
            localDeviceId = deviceId,
            backupPipeline = pipeline,
            masterKeyProvider = { null as MasterKey? },
            clockEpochMs = clock
        )
        return Triple(repo, localStore, storage)
    }

    private fun sampleFile(fileId: String, folderId: String, updatedAt: Long) = VaultFile(
        fileId = fileId,
        folderId = folderId,
        blobId = "b".repeat(32),
        encryptedDekBase64 = "dek",
        displayName = "$fileId.jpg",
        mimeType = "image/jpeg",
        plainSizeBytes = 1024L,
        encryptedSizeBytes = 1080L,
        chunkSizeBytes = 4_194_304,
        contentHashHex = "a".repeat(64),
        originalCreatedAtEpochMs = 1_000L,
        updatedAtEpochMs = updatedAt,
        isDeleted = false,
        localUri = null,
        localPresenceState = LocalPresenceState.CLOUD_ONLY,
        localLastCheckedAtEpochMs = null
    )

    @Test
    fun moveFilesOfflineIsAtomicSkipsNoOpsAndUndoBumpsUpdatedAtAndEnqueuesNewOps() = runTest {
        var now = 10_000L
        val (repo, store, storage) = buildRepo(clock = { now })

        store.upsertFolder(VaultFolder("main", null, "Main", true, 1L, 1L, false, "d"))
        store.upsertFolder(VaultFolder("trips", "main", "Trips", false, 1L, 1L, false, "d"))
        store.upsertFolder(VaultFolder("receipts", "main", "Receipts", false, 1L, 1L, false, "d"))

        store.upsertFileRecord(StoredFileRecord(sampleFile("f1", "main", 5_000L), "d"))
        store.upsertFileRecord(StoredFileRecord(sampleFile("f2", "trips", 12_000L), "d")) // ahead of clock
        store.upsertFileRecord(StoredFileRecord(sampleFile("f3", "receipts", 5_000L), "d")) // already in target

        val moveRes = repo.moveFilesWithUndo(listOf("f1", "f2", "f3"), "receipts")
        assertTrue(moveRes is CipherSiloResult.Success)
        val token = (moveRes as CipherSiloResult.Success).value
        assertEquals(mapOf("f1" to "main", "f2" to "trips"), token.previousFolderByFileId)
        assertEquals(0, storage.putCount)

        // f2's updatedAt must be strictly greater than prior 12_000L even though clock is 10_000L.
        val f1Moved = store.getFileRecordById("f1")!!.file
        val f2Moved = store.getFileRecordById("f2")!!.file
        assertEquals("receipts", f1Moved.folderId)
        assertEquals("receipts", f2Moved.folderId)
        assertEquals(10_000L, f1Moved.updatedAtEpochMs)
        assertTrue(f2Moved.updatedAtEpochMs > 12_000L)

        val opsAfterMove = store.getPendingJournalOps()
        assertEquals(2, opsAfterMove.size)

        // Simulate clock not advancing before Undo; Undo MUST produce strictly newer timestamps & NEW ops.
        val undoRes = repo.undoMoveFiles(token)
        assertTrue(undoRes is CipherSiloResult.Success)

        val f1Undone = store.getFileRecordById("f1")!!.file
        val f2Undone = store.getFileRecordById("f2")!!.file
        assertEquals("main", f1Undone.folderId)
        assertEquals("trips", f2Undone.folderId)
        assertTrue(f1Undone.updatedAtEpochMs > f1Moved.updatedAtEpochMs)
        assertTrue(f2Undone.updatedAtEpochMs > f2Moved.updatedAtEpochMs)
        // Never deletes previously queued ops; appends new forward ops!
        assertEquals(4, store.getPendingJournalOps().size)
    }

    @Test
    fun moveFolderProtectsMainRootBlocksCyclesAndAllowsValidReparent() = runTest {
        val (repo, store, _) = buildRepo(clock = { 20_000L })

        store.upsertFolder(VaultFolder("main", null, "Main", true, 1L, 1L, false, "d"))
        store.upsertFolder(VaultFolder("parent", "main", "Parent", false, 1L, 50L, false, "d"))
        store.upsertFolder(VaultFolder("child", "parent", "Child", false, 1L, 50L, false, "d"))
        store.upsertFolder(VaultFolder("grandchild", "child", "Grandchild", false, 1L, 50L, false, "d"))
        store.upsertFolder(VaultFolder("other", "main", "Other", false, 1L, 50L, false, "d"))

        assertEquals(
            CipherSiloError.VaultError.CannotMoveMainRoot,
            repo.moveFolder("main", "other").errorOrNull()
        )
        assertEquals(
            CipherSiloError.VaultError.InvalidFolderMoveCycle,
            repo.moveFolder("parent", "parent").errorOrNull()
        )
        assertEquals(
            CipherSiloError.VaultError.InvalidFolderMoveCycle,
            repo.moveFolder("parent", "child").errorOrNull()
        )
        assertEquals(
            CipherSiloError.VaultError.InvalidFolderMoveCycle,
            repo.moveFolder("parent", "grandchild").errorOrNull()
        )

        val valid = repo.moveFolder("child", "other")
        assertTrue(valid is CipherSiloResult.Success)
        assertEquals("other", (valid as CipherSiloResult.Success).value.parentId)
        assertEquals(1, store.getPendingJournalOps().size)
    }
}
