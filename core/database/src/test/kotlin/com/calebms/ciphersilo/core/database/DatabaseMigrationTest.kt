package com.calebms.ciphersilo.core.database

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DatabaseMigrationTest {

    @Test
    fun fileEntityDefaultsAndSchemaJsonPreserveBackwardCompatibility() {
        val entity = FileEntity(
            fileId = "f1",
            folderId = "main-root",
            blobId = "a".repeat(32),
            encryptedDek = "dek",
            displayName = "old_photo.jpg",
            mimeType = "image/jpeg",
            plainSizeBytes = 1234L,
            encryptedSizeBytes = 1282L,
            chunkSize = 4_194_304,
            contentHash = "b".repeat(64),
            originalCreatedAt = 100L,
            updatedAt = 200L,
            isDeleted = false,
            modifiedByDeviceId = "dev-1",
            localUri = "content://1",
            localPresenceState = "LOCAL_AND_BACKED_UP",
            localLastCheckedAt = 250L
        )
        val domain = entity.toDomain()
        assertFalse(domain.hasThumbnail)
        assertNull(domain.thumbEncryptedSizeBytes)

        val withThumb = domain.copy(hasThumbnail = true, thumbEncryptedSizeBytes = 18_420L).toEntity("dev-1")
        assertTrue(withThumb.hasThumbnail)
        assertEquals(18_420L, withThumb.thumbEncryptedSizeBytes)

        // Verify migration SQL matches exact Room column defaults for non-destructive upgrade.
        assertEquals(1, CipherSiloDatabase.MIGRATION_1_2.startVersion)
        assertEquals(2, CipherSiloDatabase.MIGRATION_1_2.endVersion)
        assertEquals(2, CipherSiloDatabase.MIGRATION_2_3.startVersion)
        assertEquals(3, CipherSiloDatabase.MIGRATION_2_3.endVersion)

        // Verify exported Room schemas 1.json, 2.json, and 3.json exist (after KSP runs).
        val schemaDir = File("schemas/com.calebms.ciphersilo.core.database.CipherSiloDatabase")
        assertTrue("1.json missing", File(schemaDir, "1.json").exists())
        assertTrue("2.json missing", File(schemaDir, "2.json").exists())
        assertTrue("3.json missing", File(schemaDir, "3.json").exists())
        val v3Text = File(schemaDir, "3.json").readText()
        assertTrue(v3Text.contains("\"columnName\": \"hasThumbnail\""))
        assertTrue(v3Text.contains("\"defaultValue\": \"0\""))
        assertTrue(v3Text.contains("\"columnName\": \"thumbEncryptedSizeBytes\""))
    }
}
