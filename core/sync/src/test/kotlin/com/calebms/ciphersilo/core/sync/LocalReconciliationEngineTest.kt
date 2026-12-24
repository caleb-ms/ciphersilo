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

    @Test
    fun reconcilesNonMediaFilesFromPersistedSafTreesByExactSizeAndBlake3WithZeroUploadsOrJournalOps() = runTest {
        val store = InMemoryVaultLocalStore()
        val files = mapOf(
            "doc-pdf" to ("report.pdf" to "pdf-content-bytes-2026".encodeToByteArray()),
            "doc-docx" to ("notes.docx" to "docx-content-bytes-abc".encodeToByteArray()),
            "doc-pptx" to ("deck.pptx" to "pptx-content-bytes-xyz123".encodeToByteArray()),
            "doc-mp3" to ("song.mp3" to "mp3-audio-payload-99999".encodeToByteArray()),
            "doc-md" to ("readme.md" to "# Hello CipherSilo\n".encodeToByteArray()),
            "doc-mismatch" to ("same-size.pdf" to "1234567890123456789012".encodeToByteArray())
        )
        val realDocs = files.filterKeys { it != "doc-mismatch" }
        realDocs.forEach { (id, pair) ->
            store.upsertFileRecord(StoredFileRecord(vaultFile(id, pair.second, LocalPresenceState.CLOUD_ONLY), "d"))
        }
        val wrongHashBytes = "wrong-hash-same-len-!!".encodeToByteArray()
        assertEquals(files.getValue("doc-mismatch").second.size, wrongHashBytes.size)
        store.upsertFileRecord(StoredFileRecord(vaultFile("doc-mismatch", wrongHashBytes, LocalPresenceState.CLOUD_ONLY), "d"))

        val safTreeOk = "content://com.android.externalstorage.documents/tree/primary%3ADocuments"
        val safTreeRevoked = "content://com.android.externalstorage.documents/tree/primary%3ARevoked"
        val localContents = files.mapKeys { (id, _) -> "content://saf/$id" }

        val mediaSource = object : LocalMediaSource {
            override suspend fun scanRule(rule: BackupRule): List<LocalMediaCandidate> = emptyList()
            override suspend fun scanSafTreeMatchingSizes(
                treeUriString: String,
                targetSizesBytes: Set<Long>
            ): List<LocalMediaCandidate> {
                if (treeUriString == safTreeRevoked) error("SecurityException: revoked tree URI")
                if (treeUriString != safTreeOk) return emptyList()
                return files.entries
                    .filter { it.value.second.size.toLong() in targetSizesBytes }
                    .map { (id, pair) ->
                        LocalMediaCandidate(
                            localUri = "content://saf/$id",
                            displayName = pair.first,
                            mimeType = "application/octet-stream",
                            sizeBytes = pair.second.size.toLong(),
                            dateAddedEpochMs = 10L,
                            dateModifiedEpochSec = 10L,
                            relativePath = treeUriString
                        )
                    }
            }
            override suspend fun exists(localUri: String): Boolean = localUri in localContents
            override fun openInputStream(localUri: String): InputStream =
                ByteArrayInputStream(localContents.getValue(localUri).second)
        }

        val engine = LocalReconciliationEngine(
            localStore = store,
            mediaSource = mediaSource,
            reconciliationSafTreeUrisProvider = { listOf(safTreeOk, safTreeRevoked) }
        )

        val summary = engine.reconcile()
        assertEquals(5, summary.matchedCount)
        assertEquals(1, summary.remainingCloudOnlyCount)

        realDocs.keys.forEach { id ->
            val rec = store.getFileRecordById(id)!!.file
            assertEquals(LocalPresenceState.LOCAL_AND_BACKED_UP, rec.localPresenceState)
            assertEquals("content://saf/$id", rec.localUri)
        }
        // Same-size different-hash file MUST remain CLOUD_ONLY.
        val mismatch = store.getFileRecordById("doc-mismatch")!!.file
        assertEquals(LocalPresenceState.CLOUD_ONLY, mismatch.localPresenceState)
        assertNull(mismatch.localUri)

        // Zero side effects: no uploads, no rules created, no journal ops.
        assertEquals(0, store.getBackupRules().size)
        assertEquals(0, store.getPendingJournalOps().size)
        assertEquals(0, store.getPendingTransfers().size)
    }

    @Test
    fun traverseSafDocumentTreeHandlesCyclicDirectoriesAndPerDirectoryFailuresSafely() {
        val tree = mapOf(
            "root" to listOf(
                SafDocumentEntry("dirA", "A", "vnd.android.document/directory", 0L, 1L, isDirectory = true),
                SafDocumentEntry("dirFail", "Locked", "vnd.android.document/directory", 0L, 1L, isDirectory = true),
                SafDocumentEntry("f1", "a.pdf", "application/pdf", 123L, 1L, isDirectory = false)
            ),
            "dirA" to listOf(
                SafDocumentEntry("dirB", "B", "vnd.android.document/directory", 0L, 1L, isDirectory = true),
                SafDocumentEntry("f2", "b.md", "text/markdown", 45L, 1L, isDirectory = false)
            ),
            "dirB" to listOf(
                // Cycle back to root & dirA!
                SafDocumentEntry("root", "root-cycle", "vnd.android.document/directory", 0L, 1L, isDirectory = true),
                SafDocumentEntry("dirA", "a-cycle", "vnd.android.document/directory", 0L, 1L, isDirectory = true),
                SafDocumentEntry("f3", "c.mp3", "audio/mpeg", 999L, 1L, isDirectory = false),
                SafDocumentEntry("f2", "b-dup.md", "text/markdown", 45L, 1L, isDirectory = false)
            )
        )

        val visited = traverseSafDocumentTree("root") { dirId ->
            if (dirId == "dirFail") error("unreadable directory")
            tree[dirId].orEmpty()
        }

        assertEquals(listOf("f1", "f2", "f3"), visited.map { it.documentId })
    }
}
