package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.PreviewLoadState
import com.calebms.ciphersilo.core.model.VaultFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PreviewMediaCacheManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleFile(id: String, name: String, sizeBytes: Long) = VaultFile(
        fileId = id,
        folderId = "main",
        blobId = "c".repeat(32),
        encryptedDekBase64 = "dek",
        displayName = name,
        mimeType = "image/jpeg",
        plainSizeBytes = sizeBytes,
        encryptedSizeBytes = sizeBytes + 64L,
        chunkSizeBytes = 4_194_304,
        contentHashHex = "d".repeat(64),
        originalCreatedAtEpochMs = 1L,
        updatedAtEpochMs = 1L,
        isDeleted = false,
        localUri = null,
        localPresenceState = LocalPresenceState.CLOUD_ONLY,
        localLastCheckedAtEpochMs = null
    )

    @Test
    fun rejectsPreviewWhenDiskHeadroomBelowSafetyBuffer() = runTest {
        val dir = File(tempFolder.root, "media_preview")
        val buffer = 50L * 1024L * 1024L
        val file = sampleFile("f1", "sunset.jpg", 10L * 1024L * 1024L)
        var decryptCalled = false

        val manager = PreviewMediaCacheManager(
            previewDir = dir,
            availableBytesProvider = { file.plainSizeBytes + buffer - 1L },
            decryptToStream = { _, _, _, _ ->
                decryptCalled = true
                CipherSiloResult.Success(0L)
            }
        )

        val states = manager.loadPreview(file).toList()
        assertEquals(1, states.size)
        val err = states.first() as PreviewLoadState.Error
        assertTrue(err.isInsufficientStorage)
        assertTrue(!decryptCalled)
    }

    @Test
    fun streamsUsesOpaqueNameRetainsWindowAndCleansUpTempOnFailure() = runTest {
        val dir = File(tempFolder.root, "media_preview")
        val payload = "decrypted-photo-bytes".encodeToByteArray()
        val f1 = sampleFile("file-one", "my_secret_vacation.jpg", payload.size.toLong())
        val f2 = sampleFile("file-two", "other_secret.jpg", payload.size.toLong())
        val fFail = sampleFile("file-fail", "broken.jpg", payload.size.toLong())

        val manager = PreviewMediaCacheManager(
            previewDir = dir,
            availableBytesProvider = { 500L * 1024L * 1024L },
            decryptToStream = { fileId, output, onProgress, _ ->
                if (fileId == "file-fail") {
                    output.write("partial".encodeToByteArray())
                    CipherSiloResult.Failure(CipherSiloError.NetworkError.Offline())
                } else {
                    output.write(payload)
                    onProgress(payload.size.toLong())
                    CipherSiloResult.Success(payload.size.toLong())
                }
            }
        )

        val s1 = manager.loadPreview(f1).toList()
        assertTrue(s1.last() is PreviewLoadState.Ready)
        assertNotNull(manager.getCachedPreviewUri("file-one"))

        // Opaque filename MUST NOT contain the user's plaintext displayName.
        val cachedNames = dir.listFiles()!!.map { it.name }
        assertTrue(cachedNames.none { it.contains("secret") || it.contains("vacation") })

        assertTrue(manager.loadPreview(f2).toList().last() is PreviewLoadState.Ready)
        manager.retainOnlyPreviews(setOf("file-two"))
        assertNull(manager.getCachedPreviewUri("file-one"))
        assertNotNull(manager.getCachedPreviewUri("file-two"))

        // Failed decrypt removes partial .tmp file.
        val failStates = manager.loadPreview(fFail).toList()
        assertTrue(failStates.last() is PreviewLoadState.Error)
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })

        manager.clearAllPreviews()
        assertEquals(0, dir.listFiles()?.size ?: 0)
    }

    @Test
    fun deletesTempFileOnCancellation() = runTest {
        val dir = File(tempFolder.root, "media_preview")
        val fCancel = sampleFile("file-cancel", "large.mp4", 1024L)
        val manager = PreviewMediaCacheManager(
            previewDir = dir,
            availableBytesProvider = { 500L * 1024L * 1024L },
            decryptToStream = { _, output, _, _ ->
                output.write("partial-bytes".encodeToByteArray())
                throw CancellationException("cancelled")
            }
        )

        var cancelled = false
        try {
            manager.loadPreview(fCancel).toList()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(0, dir.listFiles()?.size ?: 0)
    }

    @Test
    fun preservesSafeDocumentExtensionsWithOpaqueNamesAndCleansUp() = runTest {
        val dir = File(tempFolder.root, "media_preview")
        val payload = "sample-document-payload".encodeToByteArray()
        val docs = listOf(
            sampleFile("doc-pdf", "confidential_tax_return.pdf", payload.size.toLong()).copy(mimeType = "application/pdf"),
            sampleFile("doc-md", "private_journal.md", payload.size.toLong()).copy(mimeType = "text/markdown"),
            sampleFile("doc-txt", "secret_notes.txt", payload.size.toLong()).copy(mimeType = "text/plain"),
            sampleFile("doc-docx", "board_memo.docx", payload.size.toLong())
                .copy(mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
        )
        val expectedExts = listOf(".pdf", ".md", ".txt", ".docx")

        val manager = PreviewMediaCacheManager(
            previewDir = dir,
            availableBytesProvider = { 500L * 1024L * 1024L },
            decryptToStream = { _, output, _, _ ->
                output.write(payload)
                CipherSiloResult.Success(payload.size.toLong())
            }
        )

        docs.zip(expectedExts).forEach { (doc, ext) ->
            val states = manager.loadPreview(doc).toList()
            val ready = states.last() as PreviewLoadState.Ready
            assertTrue("Expected $ext suffix in ${ready.localFileUri}", ready.localFileUri.endsWith(ext))
            val fileName = File(java.net.URI(ready.localFileUri)).name
            assertTrue(
                "Cache name leaked plaintext displayName: $fileName",
                !fileName.contains("confidential") && !fileName.contains("private") &&
                    !fileName.contains("secret") && !fileName.contains("board")
            )
            manager.clearPreview(doc.fileId)
            assertNull(manager.getCachedPreviewUri(doc.fileId))
        }
        assertEquals(0, dir.listFiles()?.size ?: 0)
    }
}
