package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.database.StoredFileRecord
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.VaultFile
import kotlinx.coroutines.test.runTest
import org.apache.commons.codec.digest.Blake3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class LocalReconciliationEngineTest {

    private fun blake3Hex(bytes: ByteArray): String {
        val hasher = Blake3.initHash()
        hasher.update(bytes)
        val digest = ByteArray(32)
        hasher.doFinalize(digest)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun vaultFile(
        fileId: String,
        plainBytes: ByteArray,
        presence: LocalPresenceState = LocalPresenceState.CLOUD_ONLY,
        localUri: String? = null
    ) = VaultFile(
        fileId = fileId,
        folderId = "main-root",
        blobId = "a".repeat(31) + fileId.takeLast(1),
        encryptedDekBase64 = "dek",
        displayName = "$fileId.jpg",
        mimeType = "image/jpeg",
        plainSizeBytes = plainBytes.size.toLong(),
        encryptedSizeBytes = plainBytes.size.toLong() + 48L,
        chunkSizeBytes = 4_194_304,
        contentHashHex = blake3Hex(plainBytes),
        originalCreatedAtEpochMs = 1_000L,
        updatedAtEpochMs = 1_000L,
        isDeleted = false,
        localUri = localUri,
        localPresenceState = presence,
        localLastCheckedAtEpochMs = null
    )

    @Test
    fun matchesWithoutEnabledRulesRejectsSameSizeWrongHashAndDowngradesMissingLocal() = runTest {
        val store = InMemoryVaultLocalStore()
        // Zero enabled backup rules (simulates fresh restore!).
        val photo1Bytes = "beach-sunset-2026-bytes".encodeToByteArray()
        val photo2Bytes = "mountain-trip-bytes-!!".encodeToByteArray()
        val sameSizeDifferentBytes = "XXXXXXXXXXXXXXXXXXXXXX".encodeToByteArray() // same length as photo2Bytes
        assertEquals(photo2Bytes.size, sameSizeDifferentBytes.size)
        val deletedLocalBytes = "gone-from-phone-bytes".encodeToByteArray()

        store.upsertFileRecord(StoredFileRecord(vaultFile("1", photo1Bytes, LocalPresenceState.CLOUD_ONLY), "d"))
        store.upsertFileRecord(StoredFileRecord(vaultFile("2", photo2Bytes, LocalPresenceState.CLOUD_ONLY), "d"))
        store.upsertFileRecord(
            StoredFileRecord(
                vaultFile("3", deletedLocalBytes, LocalPresenceState.LOCAL_AND_BACKED_UP, localUri = "content://gone/3"),
                "d"
            )
        )

        val localFiles = mapOf(
            "content://media/1" to photo1Bytes,
            "content://media/wrong-hash" to sameSizeDifferentBytes
        )
        val mediaSource = object : LocalMediaSource {
            override suspend fun scanRule(rule: BackupRule): List<LocalMediaCandidate> = emptyList()
            override suspend fun scanAllAccessibleMatchingSizes(targetSizesBytes: Set<Long>): List<LocalMediaCandidate> =
                localFiles.entries
                    .filter { it.value.size.toLong() in targetSizesBytes }
                    .map { (uri, bytes) ->
                        LocalMediaCandidate(uri, "renamed.jpg", "image/jpeg", bytes.size.toLong(), 1L, 1L, "")
                    }
            override suspend fun exists(localUri: String): Boolean = localUri in localFiles
            override fun openInputStream(localUri: String): InputStream = ByteArrayInputStream(localFiles.getValue(localUri))
        }

        val engine = LocalReconciliationEngine(store, mediaSource, clockEpochMs = { 50_000L })
        val summary = engine.reconcile()

        assertEquals(1, summary.matchedCount)
        assertEquals(1, summary.downgradedCount)
        assertEquals(2, summary.remainingCloudOnlyCount)

        // Matched strictly by plainSizeBytes + BLAKE3 hash even though filename differs.
        val f1 = store.getFileRecordById("1")!!.file
        assertEquals(LocalPresenceState.LOCAL_AND_BACKED_UP, f1.localPresenceState)
        assertEquals("content://media/1", f1.localUri)

        // Same size but different hash MUST NOT falsely match!
        val f2 = store.getFileRecordById("2")!!.file
        assertEquals(LocalPresenceState.CLOUD_ONLY, f2.localPresenceState)
        assertNull(f2.localUri)

        // Unreadable LOCAL_AND_BACKED_UP record downgrades cleanly to CLOUD_ONLY.
        val f3 = store.getFileRecordById("3")!!.file
        assertEquals(LocalPresenceState.CLOUD_ONLY, f3.localPresenceState)
        assertNull(f3.localUri)

        // Zero journal ops emitted (device-local presence only!) and zero uploads enqueued.
        assertEquals(0, store.getPendingJournalOps().size)
        assertEquals(0, store.getPendingTransfers().size)
    }

    @Test
    fun preDownloadSingleFileCheckLinksExistingLocalCopy() = runTest {
        val store = InMemoryVaultLocalStore()
        val payload = "already-on-device-payload".encodeToByteArray()
        val vf = vaultFile("9", payload, LocalPresenceState.CLOUD_ONLY)
        store.upsertFileRecord(StoredFileRecord(vf, "d"))

        val mediaSource = object : LocalMediaSource {
            override suspend fun scanRule(rule: BackupRule): List<LocalMediaCandidate> = emptyList()
            override suspend fun scanAllAccessibleMatchingSizes(targetSizesBytes: Set<Long>): List<LocalMediaCandidate> =
                if (payload.size.toLong() in targetSizesBytes) {
                    listOf(LocalMediaCandidate("content://local/9", "copy.jpg", "image/jpeg", payload.size.toLong(), 1L, 1L, ""))
                } else emptyList()
            override suspend fun exists(localUri: String): Boolean = localUri == "content://local/9"
            override fun openInputStream(localUri: String): InputStream = ByteArrayInputStream(payload)
        }

        val engine = LocalReconciliationEngine(store, mediaSource)
        val matched = engine.findLocalMatchForSingleFile(vf)
        assertNotNull(matched)
        assertEquals("content://local/9", matched)
        assertEquals(LocalPresenceState.LOCAL_AND_BACKED_UP, store.getFileRecordById("9")!!.file.localPresenceState)
    }
}
