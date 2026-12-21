package com.calebms.ciphersilo.feature.vault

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
        assertEquals(VaultMediaFilter.FILES, classifyMedia("audio/mpeg", "song.mp3"))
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
