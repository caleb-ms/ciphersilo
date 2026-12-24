package com.calebms.ciphersilo.core.sync

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

class LocalFileExporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun formatSafTreeDisplayNameProducesHumanReadablePathsWithoutRawEncoding() {
        assertEquals(
            "Documents › MyVault",
            formatSafTreeDisplayName("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FMyVault")
        )
        assertEquals(
            "Downloads › CipherSilo",
            formatSafTreeDisplayName("content://com.android.externalstorage.documents/tree/primary%3ADownload%2FCipherSilo")
        )
        assertEquals(
            "ABCD-1234 › Backups › 2026",
            formatSafTreeDisplayName("content://com.android.externalstorage.documents/tree/ABCD-1234%3ABackups%2F2026")
        )
        assertEquals(
            "Documents › My Files",
            formatSafTreeDisplayName("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FMy%20Files")
        )
        assertEquals("Custom folder", formatSafTreeDisplayName("invalid-uri"))
    }

    @Test
    fun resolveNonCollidingDisplayNamePreservesExtensionAndAvoidsOverwrites() {
        val existing = setOf("report.pdf", "Report (1).pdf", "notes")
        assertEquals("photo.jpg", resolveNonCollidingDisplayName("photo.jpg", existing))
        assertEquals("report (2).pdf", resolveNonCollidingDisplayName("report.pdf", existing))
        assertEquals("notes (1)", resolveNonCollidingDisplayName("notes", existing))
    }

    @Test
    fun customFolderExporterWritesToSafAvoidsCollisionsAndCleansUpOnWriteError() = runTest {
        val tempFile = tempFolder.newFile("sample.pdf").apply {
            writeBytes("hello-encrypted-backup".encodeToByteArray())
        }
        val createdDocs = mutableMapOf<String, ByteArrayOutputStream>()
        val existingNames = mutableSetOf("sample.pdf")
        val deletedDocs = mutableListOf<String>()
        var failWrite = false

        val bridge = object : SafDownloadFolderBridge {
            override fun isTreeWritable(treeUriString: String): Boolean = true
            override fun listChildDisplayNames(treeUriString: String): Set<String> = existingNames
            override fun createDocument(treeUriString: String, mimeType: String, displayName: String): String {
                val uri = "content://saf/doc/$displayName"
                createdDocs[uri] = ByteArrayOutputStream()
                existingNames.add(displayName)
                return uri
            }
            override fun openOutputStream(docUriString: String): OutputStream {
                if (failWrite) {
                    return object : OutputStream() {
                        override fun write(b: Int) = throw IOException("Disk full")
                        override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("Disk full")
                    }
                }
                return createdDocs.getValue(docUriString)
            }
            override fun deleteDocument(docUriString: String) {
                deletedDocs.add(docUriString)
                createdDocs.remove(docUriString)
            }
        }

        var defaultUsed = false
        val exporter = CustomFolderFileExporter(
            defaultExporter = LocalFileExporter { _, _, _ ->
                defaultUsed = true
                "content://default/1"
            },
            customDownloadTreeUriProvider = { "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FVault" },
            safBridge = bridge
        )

        // First export avoids colliding with existing "sample.pdf" -> creates "sample (1).pdf".
        val exportedUri = exporter.exportDecryptedFile(tempFile, "sample.pdf", "application/pdf")
        assertEquals("content://saf/doc/sample (1).pdf", exportedUri)
        assertFalse(defaultUsed)
        assertEquals(
            "hello-encrypted-backup",
            createdDocs.getValue(exportedUri).toByteArray().decodeToString()
        )

        // Write failure deletes the partial SAF document atomically.
        failWrite = true
        var threw = false
        try {
            exporter.exportDecryptedFile(tempFile, "sample.pdf", "application/pdf")
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(listOf("content://saf/doc/sample (2).pdf"), deletedDocs)
    }

    @Test
    fun customFolderExporterFallsBackToDefaultAndNotifiesWhenTreeRevoked() = runTest {
        val tempFile = tempFolder.newFile("pic.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val staleTree = "content://com.android.externalstorage.documents/tree/primary%3ARevoked"
        var fallbackNotifiedWith: String? = null
        var defaultUsed = false

        val exporter = CustomFolderFileExporter(
            defaultExporter = LocalFileExporter { _, _, _ ->
                defaultUsed = true
                "content://media/external/images/42"
            },
            customDownloadTreeUriProvider = { staleTree },
            safBridge = object : SafDownloadFolderBridge {
                override fun isTreeWritable(treeUriString: String): Boolean = false
                override fun listChildDisplayNames(treeUriString: String): Set<String> = emptySet()
                override fun createDocument(treeUriString: String, mimeType: String, displayName: String): String? = null
                override fun openOutputStream(docUriString: String): OutputStream? = null
                override fun deleteDocument(docUriString: String) {}
            },
            onCustomFolderFallback = { staleUri -> fallbackNotifiedWith = staleUri }
        )

        val result = exporter.exportDecryptedFile(tempFile, "pic.jpg", "image/jpeg")
        assertEquals("content://media/external/images/42", result)
        assertTrue(defaultUsed)
        assertEquals(staleTree, fallbackNotifiedWith)
    }
}
