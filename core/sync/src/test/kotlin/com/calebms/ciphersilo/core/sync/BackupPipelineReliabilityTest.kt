package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.crypto.CipherSiloCryptoEngine
import com.calebms.ciphersilo.core.database.EncryptedPreferenceStore
import com.calebms.ciphersilo.core.database.LocalKeyCipher
import com.calebms.ciphersilo.core.database.StoredFileRecord
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BackupSourceType
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.ObjectMetadata
import com.calebms.ciphersilo.core.model.SyncPreferences
import com.calebms.ciphersilo.core.model.TransferDirection
import com.calebms.ciphersilo.core.model.TransferStatus
import com.calebms.ciphersilo.core.model.TransferTask
import com.calebms.ciphersilo.core.model.VaultFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.apache.commons.codec.digest.Blake3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

class BackupPipelineReliabilityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val crypto = CipherSiloCryptoEngine(TestSodiumPrimitives())

    private fun blake3Hex(bytes: ByteArray): String {
        val h = Blake3.initHash()
        h.update(bytes)
        val out = ByteArray(32)
        h.doFinalize(out)
        return out.joinToString("") { "%02x".format(it) }
    }

    @Test
    fun detectsCopiedFileWithOldTimestampWithoutRehashingAlreadyBackedUpFiles() = runTest {
        val store = InMemoryVaultLocalStore()
        val storage = InMemoryStorageProvider()
        val existingBytes = "already-backed-up-bytes".encodeToByteArray()
        val copiedOldBytes = "copied-with-historical-mtime".encodeToByteArray()

        // Rule already has lastScanCursor = 5000.
        store.upsertBackupRule(
            BackupRule(
                ruleId = "r-cam",
                sourceType = BackupSourceType.MEDIASTORE_BUCKET,
                sourceIdentifier = "DCIM/Camera",
                sourceLabel = "Camera",
                targetFolderId = "main-root",
                enabled = true,
                includeVideos = true,
                createdAtEpochMs = 1L,
                lastScanCursor = "5000"
            )
        )
        store.upsertFileRecord(
            StoredFileRecord(
                VaultFile(
                    fileId = "existing-1",
                    folderId = "main-root",
                    blobId = "b".repeat(32),
                    encryptedDekBase64 = "dek",
                    displayName = "old.jpg",
                    mimeType = "image/jpeg",
                    plainSizeBytes = existingBytes.size.toLong(),
                    encryptedSizeBytes = existingBytes.size.toLong() + 48L,
                    chunkSizeBytes = 4_194_304,
                    contentHashHex = blake3Hex(existingBytes),
                    originalCreatedAtEpochMs = 1_000L,
                    updatedAtEpochMs = 1_000L,
                    isDeleted = false,
                    localUri = "content://media/existing",
                    localPresenceState = LocalPresenceState.LOCAL_AND_BACKED_UP,
                    localLastCheckedAtEpochMs = 1_000L
                ),
                modifiedByDeviceId = "dev-1"
            )
        )

        val streamOpens = mutableMapOf<String, AtomicInteger>()
        val localFiles = mapOf(
            "content://media/existing" to (existingBytes to 1_000L),
            "content://media/copied-old" to (copiedOldBytes to 500L), // Older than cursor 5000!
            "content://media/unreadable" to ("boom".encodeToByteArray() to 6_000L)
        )
        val mediaSource = object : LocalMediaSource {
            override suspend fun scanRule(rule: BackupRule): List<LocalMediaCandidate> {
                val minSec = rule.lastScanCursor?.toLongOrNull() ?: 0L
                return localFiles.entries
                    .filter { it.value.second >= minSec }
                    .map { (uri, pair) ->
                        LocalMediaCandidate(
                            localUri = uri,
                            displayName = uri.substringAfterLast('/'),
                            mimeType = "image/jpeg",
                            sizeBytes = pair.first.size.toLong(),
                            dateAddedEpochMs = pair.second * 1000L,
                            dateModifiedEpochSec = pair.second,
                            relativePath = "DCIM/Camera"
                        )
                    }
            }
            override suspend fun exists(localUri: String): Boolean = localUri in localFiles
            override fun openInputStream(localUri: String): InputStream {
                streamOpens.getOrPut(localUri) { AtomicInteger(0) }.incrementAndGet()
                if (localUri == "content://media/unreadable") {
                    throw IOException("Transient unreadable file")
                }
                return ByteArrayInputStream(localFiles.getValue(localUri).first)
            }
        }

        val engine = BackupPipelineEngine(
            storage = storage,
            crypto = crypto,
            localStore = store,
            mediaSource = mediaSource,
            localDeviceId = "dev-1",
            deviceFriendlyName = "Test"
        )

        crypto.generateMasterKey().use { mk ->
            val res = engine.runBackupCycle(mk, SyncPreferences(), isManualTrigger = true)
            assertTrue("Expected success, got $res", res is CipherSiloResult.Success)
            val report = (res as CipherSiloResult.Success).value
            assertEquals(1, report.uploadedCount)

            // Already-backed-up (localUri, sizeBytes) file was NEVER re-opened/re-hashed!
            assertEquals(0, streamOpens["content://media/existing"]?.get() ?: 0)
            // Unreadable file did NOT abort scanning the copied historical-mtime file!
            assertTrue((streamOpens["content://media/copied-old"]?.get() ?: 0) >= 1)
            assertTrue(store.getAllFileRecordsIncludingDeleted().any { it.file.localUri == "content://media/copied-old" })
        }
    }

    @Test
    fun retriesFailedTaskWithoutDuplicatesAndContinuesAfterPerFileFailure() = runTest {
        val store = InMemoryVaultLocalStore()
        val baseStorage = InMemoryStorageProvider()
        var failBlobKeyCount = 0
        val storage = object : com.calebms.ciphersilo.core.model.StorageProvider by baseStorage {
            override suspend fun putObject(
                key: String,
                contentLength: Long,
                contentType: String,
                bodyProvider: () -> InputStream
            ): CipherSiloResult<ObjectMetadata> {
                if (key.startsWith("blobs/") && failBlobKeyCount > 0) {
                    failBlobKeyCount--
                    return CipherSiloResult.Failure(CipherSiloError.NetworkError.Timeout("timeout"))
                }
                return baseStorage.putObject(key, contentLength, contentType, bodyProvider)
            }
        }

        val bytesA = "file-a-bytes-12345".encodeToByteArray()
        val bytesB = "file-b-bytes-67890".encodeToByteArray()
        val localFiles = mapOf(
            "content://a" to bytesA,
            "content://b" to bytesB
        )
        store.upsertBackupRule(
            BackupRule("r1", BackupSourceType.MEDIASTORE_BUCKET, "DCIM/Camera", "Camera", "main-root", true, true, 1L)
        )
        val mediaSource = object : LocalMediaSource {
            override suspend fun scanRule(rule: BackupRule): List<LocalMediaCandidate> =
                localFiles.entries.map { (uri, b) ->
                    LocalMediaCandidate(uri, uri.substringAfterLast('/'), "image/jpeg", b.size.toLong(), 1000L, 10L, "DCIM/Camera")
                }
            override suspend fun exists(localUri: String): Boolean = localUri in localFiles
            override fun openInputStream(localUri: String): InputStream = ByteArrayInputStream(localFiles.getValue(localUri))
        }

        val engine = BackupPipelineEngine(
            storage = storage,
            crypto = crypto,
            localStore = store,
            mediaSource = mediaSource,
            localDeviceId = "dev-1",
            deviceFriendlyName = "Test"
        )

        crypto.generateMasterKey().use { mk ->
            // First file fails transiently, second file still succeeds AND flushes journal!
            failBlobKeyCount = 1
            val first = engine.runBackupCycle(mk, SyncPreferences(), isManualTrigger = true)
            assertTrue(first is CipherSiloResult.Success)
            val r1 = (first as CipherSiloResult.Success).value
            assertEquals(1, r1.uploadedCount)
            assertEquals(1, r1.failedCount)
            assertTrue(r1.hasTransientFailure)
            assertEquals(2, store.observeTransferQueue().first().size)
            // Cursor must NOT advance when failedCount > 0.
            assertEquals(null, store.getBackupRules().first().lastScanCursor)

            // Next manual Sync Now retries the FAILED task without creating duplicate rows!
            val second = engine.runBackupCycle(mk, SyncPreferences(), isManualTrigger = true)
            assertTrue(second is CipherSiloResult.Success)
            val r2 = (second as CipherSiloResult.Success).value
            assertEquals(1, r2.uploadedCount)
            assertEquals(0, r2.failedCount)
            assertEquals(2, store.observeTransferQueue().first().size)
            assertTrue(store.observeTransferQueue().first().all { it.status == TransferStatus.COMPLETED })
            assertEquals("10", store.getBackupRules().first().lastScanCursor)
        }
    }

    @Test
    fun tabSwitchCancellingCallerDoesNotCancelAppScopedManualSync() = runTest {
        val store = InMemoryVaultLocalStore()
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val baseStorage = InMemoryStorageProvider()
        val storage = object : com.calebms.ciphersilo.core.model.StorageProvider by baseStorage {
            override suspend fun listObjects(prefix: String, maxKeys: Int, continuationToken: String?): CipherSiloResult<com.calebms.ciphersilo.core.model.ObjectListPage> {
                started.complete(Unit)
                gate.await()
                return baseStorage.listObjects(prefix, maxKeys, continuationToken).also {
                    if (prefix == com.calebms.ciphersilo.core.model.CryptoConstants.JOURNALS_PREFIX) {
                        finished.complete(Unit)
                    }
                }
            }
        }
        val mediaSource = object : LocalMediaSource {
            override suspend fun scanRule(rule: BackupRule) = emptyList<LocalMediaCandidate>()
            override suspend fun exists(localUri: String) = false
            override fun openInputStream(localUri: String) = error("unused")
        }
        val secretStore = EncryptedPreferenceStore(
            storageFile = File(tempFolder.root, "secrets.enc"),
            cipher = object : LocalKeyCipher {
                override fun encrypt(plaintext: ByteArray) = plaintext
                override fun decrypt(ciphertext: ByteArray) = ciphertext
            }
        )
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            crypto.generateMasterKey().use { mk ->
                val pipeline = BackupPipelineEngine(
                    storage = storage,
                    crypto = crypto,
                    localStore = store,
                    mediaSource = mediaSource,
                    localDeviceId = "dev-1",
                    deviceFriendlyName = "Test"
                )
                val repo = DefaultVaultRepository(
                    storage = storage,
                    crypto = crypto,
                    localStore = store,
                    secretStore = secretStore,
                    localDeviceId = "dev-1",
                    backupPipeline = pipeline,
                    masterKeyProvider = { mk },
                    manualSyncScope = appScope
                )

                val callerJob = launch {
                    repo.triggerSyncNow(ignoreConstraints = false)
                }
                started.await()
                // Simulate switching away from Dashboard tab (cancelling Compose scope)!
                callerJob.cancel(CancellationException("Tab disposed"))
                callerJob.join()

                assertTrue(pipeline.syncState.value.isSyncing)
                gate.complete(Unit)
                finished.await()
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    kotlinx.coroutines.withTimeout(5_000L) {
                        pipeline.syncState.first { !it.isSyncing }
                    }
                }
                assertFalse(pipeline.syncState.value.isSyncing)
            }
        } finally {
            appScope.cancel()
        }
    }

    @Test
    fun directCancellationOfRunBackupCycleResetsSyncStateAndReconcilesRunningTask() = runTest {
        val store = InMemoryVaultLocalStore()
        val started = CompletableDeferred<Unit>()
        val neverCompletes = CompletableDeferred<Unit>()
        val baseStorage = InMemoryStorageProvider()
        val storage = object : com.calebms.ciphersilo.core.model.StorageProvider by baseStorage {
            override suspend fun listObjects(prefix: String, maxKeys: Int, continuationToken: String?): CipherSiloResult<com.calebms.ciphersilo.core.model.ObjectListPage> {
                started.complete(Unit)
                neverCompletes.await()
                return baseStorage.listObjects(prefix, maxKeys, continuationToken)
            }
        }
        store.upsertTransferTask(
            TransferTask(
                taskId = "t-running",
                direction = TransferDirection.UPLOAD,
                fileId = "f1",
                localUri = "content://f1",
                targetFolderId = "main-root",
                status = TransferStatus.RUNNING,
                bytesTransferred = 10L,
                totalBytes = 100L,
                retryCount = 0,
                createdAtEpochMs = 1L
            )
        )
        val pipeline = BackupPipelineEngine(
            storage = storage,
            crypto = crypto,
            localStore = store,
            mediaSource = object : LocalMediaSource {
                override suspend fun scanRule(rule: BackupRule) = emptyList<LocalMediaCandidate>()
                override suspend fun exists(localUri: String) = false
                override fun openInputStream(localUri: String) = error("unused")
            },
            localDeviceId = "dev-1",
            deviceFriendlyName = "Test"
        )
        crypto.generateMasterKey().use { mk ->
            val job = launch {
                pipeline.runBackupCycle(mk, SyncPreferences())
            }
            started.await()
            assertTrue(pipeline.syncState.value.isSyncing)
            job.cancel()
            job.join()
            assertFalse(pipeline.syncState.value.isSyncing)
            assertEquals(TransferStatus.QUEUED, store.getTransferTask("t-running")?.status)
        }
    }
}
