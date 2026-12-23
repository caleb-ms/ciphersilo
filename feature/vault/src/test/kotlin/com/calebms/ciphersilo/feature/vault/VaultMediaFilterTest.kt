package com.calebms.ciphersilo.feature.vault

import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultMediaFilterTest {

    @Test
    fun classifiesByMimeTypeFirstAndFallsBackToExtension() {
        assertEquals(VaultMediaFilter.PHOTOS, classifyMedia("image/jpeg", "unknown.bin"))
        assertEquals(VaultMediaFilter.PHOTOS, classifyMedia("image/heic", "IMG_001"))
        assertEquals(VaultMediaFilter.VIDEOS, classifyMedia("video/mp4", "clip"))
        assertEquals(VaultMediaFilter.FILES, classifyMedia("application/pdf", "photo.jpg"))

        // Blank or octet-stream MIME falls back to lowercase extension.
        for (ext in listOf("jpg", "JPEG", "png", "webp", "heic", "heif", "gif", "avif", "dng")) {
            assertEquals("Expected photo for .$ext", VaultMediaFilter.PHOTOS, classifyMedia("", "item.$ext"))
            assertEquals(
                "Expected photo for octet-stream .$ext",
                VaultMediaFilter.PHOTOS,
                classifyMedia("application/octet-stream", "item.$ext")
            )
        }
        for (ext in listOf("mp4", "MKV", "mov", "webm", "3gp", "m4v")) {
            assertEquals("Expected video for .$ext", VaultMediaFilter.VIDEOS, classifyMedia("", "clip.$ext"))
            assertEquals(
                "Expected video for octet-stream .$ext",
                VaultMediaFilter.VIDEOS,
                classifyMedia("application/octet-stream", "clip.$ext")
            )
        }
        assertEquals(VaultMediaFilter.FILES, classifyMedia("", "archive.zip"))
        assertEquals(VaultMediaFilter.FILES, classifyMedia("application/octet-stream", "notes.txt"))
        assertEquals(VaultMediaFilter.AUDIO, classifyMedia("audio/mpeg", "song.mp3"))
        assertEquals(VaultMediaFilter.AUDIO, classifyMedia("audio/flac", "master"))
        for (ext in listOf("mp3", "m4a", "wav", "ogg", "opus", "flac", "aac", "amr", "wma", "weba")) {
            assertEquals("Expected audio for .$ext", VaultMediaFilter.AUDIO, classifyMedia("", "track.$ext"))
            assertEquals(
                "Expected audio for octet-stream .$ext",
                VaultMediaFilter.AUDIO,
                classifyMedia("application/octet-stream", "track.$ext")
            )
        }
        val audioFile = VaultFile(
            fileId = "a1", folderId = "main", blobId = "b1", encryptedDekBase64 = "d",
            displayName = "podcast.mp3", mimeType = "audio/mpeg", plainSizeBytes = 100L,
            encryptedSizeBytes = 148L, chunkSizeBytes = 4_194_304, contentHashHex = "0",
            originalCreatedAtEpochMs = 1L, updatedAtEpochMs = 1L, isDeleted = false,
            localUri = null, localPresenceState = LocalPresenceState.CLOUD_ONLY, localLastCheckedAtEpochMs = 1L
        )
        assertTrue(VaultMediaFilter.ALL.matches(audioFile))
        assertTrue(VaultMediaFilter.AUDIO.matches(audioFile))
        assertFalse(VaultMediaFilter.FILES.matches(audioFile))
        assertFalse(VaultMediaFilter.PHOTOS.matches(audioFile))
        assertFalse(VaultMediaFilter.VIDEOS.matches(audioFile))
    }

    @Test
    fun globalVaultSearchFiltersLocallyAcrossFoldersAndComposesWithMediaFilter() {
        val main = VaultFolder("main", null, "Main", true, 1L, 1L, false, "d")
        val docs = VaultFolder("docs", "main", "Documents", false, 1L, 1L, false, "d")
        val music = VaultFolder("music", "main", "Report Music", false, 1L, 1L, false, "d")
        val deletedFolder = VaultFolder("del", "main", "Report Old", false, 1L, 1L, true, "d")
        val allFolders = listOf(main, docs, music, deletedFolder)

        fun file(id: String, folderId: String, name: String, mime: String, deleted: Boolean = false) = VaultFile(
            fileId = id, folderId = folderId, blobId = id, encryptedDekBase64 = "d",
            displayName = name, mimeType = mime, plainSizeBytes = 10L, encryptedSizeBytes = 58L,
            chunkSizeBytes = 4_194_304, contentHashHex = id, originalCreatedAtEpochMs = 1L,
            updatedAtEpochMs = 1L, isDeleted = deleted, localUri = null,
            localPresenceState = LocalPresenceState.CLOUD_ONLY, localLastCheckedAtEpochMs = 1L
        )

        val allFiles = listOf(
            file("f1", "docs", "annual_report.pdf", "application/pdf"),
            file("f2", "music", "report_voice.mp3", "audio/mpeg"),
            file("f3", "docs", "deleted_report.md", "text/markdown", deleted = true),
            file("f4", "main", "vacation.jpg", "image/jpeg")
        )

        val allRes = filterGlobalVaultSearch(allFiles, allFolders, "REPORT", VaultMediaFilter.ALL)
        assertEquals(listOf("music"), allRes.folders.map { it.folderId })
        assertEquals(listOf("f1", "f2"), allRes.files.map { it.fileId })

        val audioOnly = filterGlobalVaultSearch(allFiles, allFolders, "report", VaultMediaFilter.AUDIO)
        assertEquals(listOf("f2"), audioOnly.files.map { it.fileId })

        val filesOnly = filterGlobalVaultSearch(allFiles, allFolders, "report", VaultMediaFilter.FILES)
        assertEquals(listOf("f1"), filesOnly.files.map { it.fileId })

        val blank = filterGlobalVaultSearch(allFiles, allFolders, "   ", VaultMediaFilter.ALL)
        assertTrue(blank.folders.isEmpty())
        assertTrue(blank.files.isEmpty())
    }

    @Test
    fun folderTreeFlattensCycleGuardAndResolvesPath() {
        val main = VaultFolder("main", null, "Main", true, 1L, 1L, false, "d")
        val trips = VaultFolder("trips", "main", "Trips", false, 1L, 1L, false, "d")
        val y2026 = VaultFolder("y2026", "trips", "2026", false, 1L, 1L, false, "d")
        val receipts = VaultFolder("receipts", "main", "Receipts", false, 1L, 1L, false, "d")
        val deleted = VaultFolder("old", "main", "Old", false, 1L, 1L, true, "d")
        val all = listOf(receipts, y2026, trips, main, deleted)

        val tree = buildFlattenedFolderTree(all)
        assertEquals(
            listOf("main" to 0, "receipts" to 1, "trips" to 1, "y2026" to 2),
            tree.map { it.folder.folderId to it.depth }
        )

        val invalidForTrips = collectInvalidFolderMoveTargets(all, "trips")
        assertTrue("trips" in invalidForTrips)
        assertTrue("main" in invalidForTrips) // current parent
        assertTrue("y2026" in invalidForTrips) // descendant
        assertFalse("receipts" in invalidForTrips)

        assertEquals("Main / Trips / 2026", resolveFolderPath(all, "y2026"))
        assertEquals("Main", resolveFolderPath(all, "main"))
    }
}
