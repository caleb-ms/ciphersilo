package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.crypto.CipherSiloCryptoEngine
import com.calebms.ciphersilo.core.database.StoredFileRecord
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.OperationClass
import com.calebms.ciphersilo.core.model.StorageOpType
import com.calebms.ciphersilo.core.model.UsageLedgerEvent
import com.calebms.ciphersilo.core.model.UsageTimeframe
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class DualDeviceJournalSyncTest {

    private val crypto = CipherSiloCryptoEngine(TestSodiumPrimitives())

    @Test
    fun dualDeviceConcurrentEditsRenamesDeletesAndBatchingConvergeIdentically() = runTest {
        val bucket = InMemoryStorageProvider()
        val storeA = InMemoryVaultLocalStore()
        val storeB = InMemoryVaultLocalStore()
        var clockA = 1_000L
        var clockB = 1_000L

        val engineA = JournalSyncEngine(bucket, crypto, storeA, "device-a", compactionThreshold = 50, clockEpochMs = { clockA })
        val engineB = JournalSyncEngine(bucket, crypto, storeB, "device-b", compactionThreshold = 50, clockEpochMs = { clockB })

        crypto.generateMasterKey().use { mk ->
            // Baseline shared state seeded by Device A.
            val mainRoot = VaultFolder("main-root", null, "Main", isMainRoot = true, 1_000L, 1_000L, false, "device-a")
            val sharedFolderNewer = VaultFolder("folder-newer", "main-root", "InitialName", false, 1_000L, 1_000L, false, "device-a")
            val sharedFolderTie = VaultFolder("folder-tie", "main-root", "TieInitial", false, 1_000L, 1_000L, false, "device-a")
            val sharedOldFile = sampleFile("shared-old", "main-root", "obsolete_secret.pdf", 1_000L)

            engineA.recordLocalFolderMutation(mainRoot)
            engineA.recordLocalFolderMutation(sharedFolderNewer)
            engineA.recordLocalFolderMutation(sharedFolderTie)
            engineA.recordLocalFileMutation(sharedOldFile)
            assertTrue(engineA.syncCycle(mk) is CipherSiloResult.Success)
            assertTrue(engineB.pullRemoteChanges(mk) is CipherSiloResult.Success)

            // Verify batching: 4 mutations flushed into exactly 1 journal object!
            assertEquals(1, bucket.objects.keys.count { it.startsWith(CryptoConstants.JOURNALS_PREFIX) })

            // --- CONCURRENT OFFLINE MUTATIONS ON BOTH DEVICES ---
            // Device A: create Trips, rename -> 2026 Trips, add 3 files, delete shared-old, edit tie folder @ t=2500.
            clockA = 2_000L
            val trips = VaultFolder("folder-trips", "main-root", "Trips", false, 2_000L, 2_000L, false, "device-a")
            engineA.recordLocalFolderMutation(trips)
            clockA = 2_100L
            engineA.recordLocalFolderMutation(trips.copy(name = "2026 Trips", updatedAtEpochMs = 2_100L))
            for (i in 1..3) {
                engineA.recordLocalFileMutation(sampleFile("a-file-$i", "folder-trips", "vacation_$i.jpg", 2_200L + i))
            }
            engineA.recordLocalFolderMutation(sharedFolderNewer.copy(name = "DeviceAName", updatedAtEpochMs = 2_300L))
            clockA = 2_500L
            engineA.recordLocalFolderMutation(sharedFolderTie.copy(name = "TieFromA", updatedAtEpochMs = 2_500L))
            engineA.recordLocalFileMutation(sharedOldFile.copy(isDeleted = true, updatedAtEpochMs = 2_400L))

            // Device B: create Work, add 2 files, edit newer folder @ t=3000, edit tie folder @ t=2500, try reviving shared-old @ t=4000!
            clockB = 2_000L
            val work = VaultFolder("folder-work", "main-root", "Work", false, 2_000L, 2_000L, false, "device-b")
            engineB.recordLocalFolderMutation(work)
            for (i in 1..2) {
                engineB.recordLocalFileMutation(sampleFile("b-file-$i", "folder-work", "invoice_$i.pdf", 2_150L + i))
            }
            clockB = 3_000L
            engineB.recordLocalFolderMutation(sharedFolderNewer.copy(name = "DeviceBWinsNewer", updatedAtEpochMs = 3_000L))
            clockB = 2_500L
            engineB.recordLocalFolderMutation(sharedFolderTie.copy(name = "TieFromB", updatedAtEpochMs = 2_500L))
            clockB = 4_000L
            engineB.recordLocalFileMutation(sharedOldFile.copy(displayName = "resurrected_attempt.pdf", isDeleted = false, updatedAtEpochMs = 4_000L))

            // Both devices sync concurrently (flush 1 batched journal each), then pull once more to converge.
            val cycleA = (engineA.syncCycle(mk) as CipherSiloResult.Success).value
            val cycleB = (engineB.syncCycle(mk) as CipherSiloResult.Success).value
            assertEquals(2L, cycleA.flushedJournalSeq)
            assertEquals(1L, cycleB.flushedJournalSeq)
            assertEquals(3, bucket.objects.keys.count { it.startsWith(CryptoConstants.JOURNALS_PREFIX) })

            assertTrue(engineA.pullRemoteChanges(mk) is CipherSiloResult.Success)
            assertTrue(engineB.pullRemoteChanges(mk) is CipherSiloResult.Success)

            // Assert exact convergence between Device A and Device B.
            val foldersA = storeA.getAllFoldersIncludingDeleted().associateBy { it.folderId }
            val foldersB = storeB.getAllFoldersIncludingDeleted().associateBy { it.folderId }
            assertEquals(foldersA, foldersB)

            val filesA = storeA.getAllFileRecordsIncludingDeleted().associateBy { it.file.fileId }
            val filesB = storeB.getAllFileRecordsIncludingDeleted().associateBy { it.file.fileId }
            assertEquals(filesA.keys, filesB.keys)
            for (id in filesA.keys) {
                assertEquals(filesA[id]!!.file.displayName, filesB[id]!!.file.displayName)
                assertEquals(filesA[id]!!.file.isDeleted, filesB[id]!!.file.isDeleted)
                assertEquals(filesA[id]!!.file.folderId, filesB[id]!!.file.folderId)
            }

            // Semantic assertions:
            assertEquals("2026 Trips", foldersA["folder-trips"]!!.name)
            assertEquals("DeviceBWinsNewer", foldersA["folder-newer"]!!.name)
            assertEquals("TieFromB", foldersA["folder-tie"]!!.name) // "device-b" > "device-a" tie-breaker!
            assertTrue("Tombstone must prevent resurrection", filesA["shared-old"]!!.file.isDeleted)
            assertEquals(6, filesA.size) // 3 from A + 2 from B + 1 tombstoned shared-old

            // Zero plaintext filenames or folder names leaked into object keys or raw encrypted bytes!
            for ((key, bytes) in bucket.objects) {
                val asText = bytes.toString(StandardCharsets.ISO_8859_1)
                for (secretName in listOf("vacation_1.jpg", "invoice_1.pdf", "obsolete_secret.pdf", "2026 Trips")) {
                    assertFalse("Plaintext leaked in key $key", key.contains(secretName))
                    assertFalse("Plaintext leaked in encrypted body of $key", asText.contains(secretName))
                }
            }
        }
    }

    @Test
    fun snapshotCompactionAndBrandNewDeviceCHydrationSkipsOldJournals() = runTest {
        val bucket = InMemoryStorageProvider()
        val storeA = InMemoryVaultLocalStore()
        var now = 10_000L
        val engineA = JournalSyncEngine(bucket, crypto, storeA, "device-a", compactionThreshold = 3, clockEpochMs = { now })

        crypto.generateMasterKey().use { mk ->
            val main = VaultFolder("main", null, "Main", isMainRoot = true, now, now, false, "device-a")
            engineA.recordLocalFolderMutation(main)
            engineA.syncCycle(mk)

            now += 1_000L
            engineA.recordLocalFileMutation(sampleFile("f1", "main", "one.jpg", now))
            engineA.syncCycle(mk)

            now += 1_000L
            engineA.recordLocalFileMutation(sampleFile("f2", "main", "two.jpg", now))
            val compactedCycle = (engineA.syncCycle(mk) as CipherSiloResult.Success).value
            assertNotNull("Expected snapshot compaction at threshold 3", compactedCycle.createdSnapshotKey)

            // Add 1 post-snapshot journal (seq 4).
            now += 1_000L
            engineA.recordLocalFileMutation(sampleFile("f3", "main", "three.jpg", now))
            assertEquals(4L, (engineA.flushPendingJournal(mk) as CipherSiloResult.Success).value)

            // Hydrate brand-new Device C from empty store.
            bucket.getHistory.clear()
            val storeC = InMemoryVaultLocalStore()
            val engineC = JournalSyncEngine(bucket, crypto, storeC, "device-c", compactionThreshold = 50, clockEpochMs = { now })
            val rebuilt = (engineC.rebuildLocalIndexFromBucket(mk) as CipherSiloResult.Success).value

            assertNotNull(rebuilt.snapshotApplied)
            assertEquals(1, rebuilt.journalsApplied)
            assertEquals(2, bucket.getHistory.size) // ONLY 1 snapshot + 1 post-snapshot journal!
            assertEquals(
                storeA.getAllFileRecordsIncludingDeleted().map { it.file.fileId }.sorted(),
                storeC.getAllFileRecordsIncludingDeleted().map { it.file.fileId }.sorted()
            )
        }
    }

    @Test
    fun usageLedgerTimeframeSummaryAggregatesAccurately() = runTest {
        val store = InMemoryVaultLocalStore()
        val now = 100L * 24L * 60L * 60L * 1000L // day 100
        val dayMs = 24L * 60L * 60L * 1000L

        store.upsertFileRecord(
            StoredFileRecord(sampleFile("active", "main", "pic.jpg", now, plainSize = 1024L, encSize = 1072L), "dev-a")
        )
        store.upsertFileRecord(
            StoredFileRecord(sampleFile("deleted", "main", "old.jpg", now, plainSize = 9999L, encSize = 9999L).copy(isDeleted = true), "dev-a")
        )

        store.appendUsageEvent(UsageLedgerEvent("e1", now - 2L * 3600_000L, StorageOpType.PUT_OBJECT, OperationClass.CLASS_A, 500L, 0L, "sync"))
        store.appendUsageEvent(UsageLedgerEvent("e2", now - 3L * dayMs, StorageOpType.GET_OBJECT, OperationClass.CLASS_B, 0L, 200L, "vault"))
        store.appendUsageEvent(UsageLedgerEvent("e3", now - 45L * dayMs, StorageOpType.DELETE_OBJECT, OperationClass.FREE, 0L, 0L, "vault"))

        val today = store.observeUsageSummary(UsageTimeframe.TODAY, now).first()
        assertEquals(1L, today.totalFiles)
        assertEquals(1024L, today.totalVaultPlainBytes)
        assertEquals(1L, today.classAOps)
        assertEquals(0L, today.classBOps)
        assertEquals(500L, today.bytesUploaded)

        val week = store.observeUsageSummary(UsageTimeframe.LAST_7_DAYS, now).first()
        assertEquals(1L, week.classAOps)
        assertEquals(1L, week.classBOps)
        assertEquals(200L, week.bytesDownloaded)

        val all = store.observeUsageSummary(UsageTimeframe.ALL_TIME, now).first()
        assertEquals(1L, all.classAOps)
        assertEquals(1L, all.classBOps)
        assertEquals(1L, all.freeOps)
    }

    private fun sampleFile(
        id: String,
        folderId: String,
        name: String,
        updatedAt: Long,
        plainSize: Long = 1234L,
        encSize: Long = 1282L
    ): VaultFile = VaultFile(
        fileId = id,
        folderId = folderId,
        blobId = id.padEnd(32, '0').take(32).lowercase().replace(Regex("[^0-9a-f]"), "a"),
        encryptedDekBase64 = "wrapped-dek",
        displayName = name,
        mimeType = "application/octet-stream",
        plainSizeBytes = plainSize,
        encryptedSizeBytes = encSize,
        chunkSizeBytes = CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES,
        contentHashHex = "0".repeat(64),
        originalCreatedAtEpochMs = updatedAt,
        updatedAtEpochMs = updatedAt,
        isDeleted = false,
        localUri = null,
        localPresenceState = LocalPresenceState.CLOUD_ONLY,
        localLastCheckedAtEpochMs = null
    )
}
