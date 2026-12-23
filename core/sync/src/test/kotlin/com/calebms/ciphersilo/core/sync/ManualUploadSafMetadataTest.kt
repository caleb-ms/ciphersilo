package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.crypto.CipherSiloCryptoEngine
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.SyncPreferences
import com.calebms.ciphersilo.core.model.TransferDirection
import com.calebms.ciphersilo.core.model.TransferStatus
import com.calebms.ciphersilo.core.model.TransferTask
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Tests SAF document metadata resolution, MIME fallbacks, complete checkpoint creation before
 * upload, full manual upload completion for `.mp3`/`.pdf`/`.md`, and defensive recovery of
 * legacy transfer rows missing `partCheckpointsJson`.
 */
class ManualUploadSafMetadataTest {

    private class FakeSafMediaSource(
        private val docs: Map<String, Pair<LocalMediaCandidate, ByteArray>>
    ) : LocalMediaSource {
        override suspend fun scanRule(rule: BackupRule): List<LocalMediaCandidate> = emptyList()

        override suspend fun resolveDocumentMetadata(localUri: String): LocalMediaCandidate? =
            docs[localUri]?.first

        override suspend fun exists(localUri: String): Boolean = localUri in docs

        override fun openInputStream(localUri: String): InputStream =
            ByteArrayInputStream(docs.getValue(localUri).second)
    }

    @Test
    fun inferMimeTypeHandlesAudioPdfMarkdownAndFallback() {
        assertEquals("text/markdown", inferMimeTypeFromFileName("NOTES.MD", null))
        assertEquals("text/markdown", inferMimeTypeFromFileName("readme.md", "application/octet-stream"))
        assertEquals("application/pdf", inferMimeTypeFromFileName("invoice.pdf", null))
        assertEquals("audio/mpeg", inferMimeTypeFromFileName("track.mp3", "application/octet-stream"))
        assertEquals("audio/mp4", inferMimeTypeFromFileName("voice.m4a", ""))
        assertEquals("audio/wav", inferMimeTypeFromFileName("clip.wav", null))
        assertEquals("audio/ogg", inferMimeTypeFromFileName("note.ogg", null))
        assertEquals("audio/flac", inferMimeTypeFromFileName("master.flac", null))
        // Non-generic resolver MIME takes precedence.
        assertEquals("audio/x-wav", inferMimeTypeFromFileName("clip.bin", "audio/x-wav"))
    }

    @Test
    fun manualUploadResolvesRealMetadataCreatesCheckpointsAndCompletesForAudioPdfAndMd() = runTest {
        val crypto = CipherSiloCryptoEngine(TestSodiumPrimitives())
        val storage = InMemoryStorageProvider()
        val localStore = InMemoryVaultLocalStore()
        localStore.upsertFolder(VaultFolder("main-root", null, "Main", true, 1L, 1L, false, "dev-1"))

        val mp3Bytes = ByteArray(4096) { (it % 127).toByte() }
        val pdfBytes = "%PDF-1.7 sample pdf content".repeat(40).toByteArray()
        val mdBytes = "# CipherSilo Notes\n\nEncrypted markdown document.".toByteArray()

        val docs = mapOf(
            "content://com.android.providers.media.documents/document/audio%3A5905" to (
                LocalMediaCandidate(
                    localUri = "content://com.android.providers.media.documents/document/audio%3A5905",
                    displayName = "podcast_ep12.mp3",
                    mimeType = inferMimeTypeFromFileName("podcast_ep12.mp3", "application/octet-stream"),
                    sizeBytes = mp3Bytes.size.toLong(),
                    dateAddedEpochMs = 1_000L,
                    dateModifiedEpochSec = 1L,
                    relativePath = ""
                ) to mp3Bytes
            ),
            "content://com.android.providers.media.documents/document/document%3A156291" to (
                LocalMediaCandidate(
                    localUri = "content://com.android.providers.media.documents/document/document%3A156291",
                    displayName = "receipt_2026.pdf",
                    mimeType = inferMimeTypeFromFileName("receipt_2026.pdf", null),
                    sizeBytes = pdfBytes.size.toLong(),
                    dateAddedEpochMs = 2_000L,
                    dateModifiedEpochSec = 2L,
                    relativePath = ""
                ) to pdfBytes
            ),
            "content://com.android.providers.media.documents/document/document%3A156283" to (
                LocalMediaCandidate(
                    localUri = "content://com.android.providers.media.documents/document/document%3A156283",
                    displayName = "journal.md",
                    mimeType = inferMimeTypeFromFileName("journal.md", "application/octet-stream"),
                    sizeBytes = 0L, // Simulate provider returning unknown size -> must measure from stream!
                    dateAddedEpochMs = 3_000L,
                    dateModifiedEpochSec = 3L,
                    relativePath = ""
                ) to mdBytes
            )
        )

        val engine = BackupPipelineEngine(
            storage = storage,
            crypto = crypto,
            localStore = localStore,
            mediaSource = FakeSafMediaSource(docs),
            localDeviceId = "dev-1",
            deviceFriendlyName = "Test Phone"
        )

        crypto.generateMasterKey().use { mk ->
            for (uri in docs.keys) {
                val prepared = engine.prepareManualUploadTask(mk, uri, "main-root")
                assertTrue("Expected prepare success for $uri, got $prepared", prepared is CipherSiloResult.Success)
                val task = (prepared as CipherSiloResult.Success).value
                assertNotNull("Expected queued task for $uri", task)
                assertNotNull("Checkpoint must be persisted before worker starts", task!!.partCheckpointsJson)
                assertNotNull("fileId must be populated", task.fileId)
                assertTrue("totalBytes must be > 0", task.totalBytes > 0L)
            }

            val cycle = engine.runBackupCycle(mk, SyncPreferences())
            assertTrue("Expected backup cycle success, got $cycle", cycle is CipherSiloResult.Success)
            assertEquals(3, (cycle as CipherSiloResult.Success).value.uploadedCount)

            val uploadedFiles = localStore.getAllFileRecordsIncludingDeleted()
                .map { it.file }
                .filter { !it.isDeleted }
                .associateBy { it.displayName }

            assertEquals("audio/mpeg", uploadedFiles["podcast_ep12.mp3"]!!.mimeType)
            assertEquals(mp3Bytes.size.toLong(), uploadedFiles["podcast_ep12.mp3"]!!.plainSizeBytes)
            assertEquals("application/pdf", uploadedFiles["receipt_2026.pdf"]!!.mimeType)
            assertEquals(pdfBytes.size.toLong(), uploadedFiles["receipt_2026.pdf"]!!.plainSizeBytes)
            assertEquals("text/markdown", uploadedFiles["journal.md"]!!.mimeType)
            assertEquals(mdBytes.size.toLong(), uploadedFiles["journal.md"]!!.plainSizeBytes)
        }
    }

    @Test
    fun legacyTaskMissingCheckpointRebuildsAndUploadsSuccessfully() = runTest {
        val crypto = CipherSiloCryptoEngine(TestSodiumPrimitives())
        val storage = InMemoryStorageProvider()
        val localStore = InMemoryVaultLocalStore()
        localStore.upsertFolder(VaultFolder("main-root", null, "Main", true, 1L, 1L, false, "dev-1"))

        val mdBytes = "# Recovered legacy upload".toByteArray()
        val uri = "content://com.android.providers.media.documents/document/document%3A999"
        val docs = mapOf(
            uri to (
                LocalMediaCandidate(
                    localUri = uri,
                    displayName = "legacy_notes.md",
                    mimeType = "text/markdown",
                    sizeBytes = mdBytes.size.toLong(),
                    dateAddedEpochMs = 1_000L,
                    dateModifiedEpochSec = 1L,
                    relativePath = ""
                ) to mdBytes
            )
        )

        // Seed a broken legacy row with null fileId, totalBytes=0, and null partCheckpointsJson.
        localStore.upsertTransferTask(
            TransferTask(
                taskId = "legacy-1",
                direction = TransferDirection.UPLOAD,
                fileId = null,
                localUri = uri,
                targetFolderId = "main-root",
                status = TransferStatus.QUEUED,
                bytesTransferred = 0L,
                totalBytes = 0L,
                retryCount = 0,
                s3MultipartUploadId = null,
                partCheckpointsJson = null,
                createdAtEpochMs = 1_000L,
                displayName = "document%3A999"
            )
        )

        val engine = BackupPipelineEngine(
            storage = storage,
            crypto = crypto,
            localStore = localStore,
            mediaSource = FakeSafMediaSource(docs),
            localDeviceId = "dev-1",
            deviceFriendlyName = "Test Phone"
        )

        crypto.generateMasterKey().use { mk ->
            val cycle = engine.runBackupCycle(mk, SyncPreferences())
            assertTrue("Expected legacy recovery upload success, got $cycle", cycle is CipherSiloResult.Success)
            assertEquals(1, (cycle as CipherSiloResult.Success).value.uploadedCount)

            val saved = localStore.getAllFileRecordsIncludingDeleted().map { it.file }.single { !it.isDeleted }
            assertEquals("legacy_notes.md", saved.displayName)
            assertEquals("text/markdown", saved.mimeType)
            assertEquals(mdBytes.size.toLong(), saved.plainSizeBytes)
            assertEquals(CryptoConstants.computeEncryptedBlobSize(mdBytes.size.toLong()), saved.encryptedSizeBytes)
        }
    }
}
