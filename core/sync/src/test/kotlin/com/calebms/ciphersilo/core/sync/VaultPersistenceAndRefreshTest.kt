package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.crypto.CipherSiloCryptoEngine
import com.calebms.ciphersilo.core.database.EncryptedPreferenceStore
import com.calebms.ciphersilo.core.database.LocalKeyCipher
import com.calebms.ciphersilo.core.database.StoredFileRecord
import com.calebms.ciphersilo.core.model.AddressingStyle
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BackupSourceType
import com.calebms.ciphersilo.core.model.BucketConfig
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.ProviderPreset
import com.calebms.ciphersilo.core.model.StorageCredentials
import com.calebms.ciphersilo.core.model.SyncPreferences
import com.calebms.ciphersilo.core.model.VaultFile
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files

class VaultPersistenceAndRefreshTest {

    private val passThroughCipher = object : LocalKeyCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray = plaintext.copyOf()
        override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext.copyOf()
    }

    private fun testConfig() = BucketConfig(
        preset = ProviderPreset.BACKBLAZE_B2,
        endpointUrl = "https://s3.eu-central-003.backblazeb2.com",
        bucketName = "test-b2",
        region = "eu-central-003",
        addressingStyle = AddressingStyle.VIRTUAL_HOSTED,
        credentials = StorageCredentials("003key", "K003secret")
    )

    @Test
    fun nonDestructiveUnlockPreservesLocalFilesNotYetFlushedToBucket() = runTest {
        val tempDir = Files.createTempDirectory("cs-persist-").toFile()
        try {
            val storage = InMemoryStorageProvider()
            val crypto = CipherSiloCryptoEngine(TestSodiumPrimitives())
            val localStore = InMemoryVaultLocalStore()
            val secretStore = EncryptedPreferenceStore(File(tempDir, "secrets.enc"), passThroughCipher)
            val bootstrapper = VaultBootstrapper(storage, crypto, localStore, secretStore)

            val config = testConfig()
            val pass = "strong-passphrase-2026".toCharArray()
            val init = (bootstrapper.initializeNewVault(config, pass, "Phone", emptyList(), SyncPreferences())
                as CipherSiloResult.Success).value

            // Simulate a completed local upload whose journal batch wasn't flushed yet.
            val localOnlyFile = VaultFile(
                fileId = "f-local-1",
                folderId = init.mainRootFolder.folderId,
                blobId = "a".repeat(32),
                encryptedDekBase64 = "dek",
                displayName = "IMG_LOCAL_1.jpg",
                mimeType = "image/jpeg",
                plainSizeBytes = 1024L,
                encryptedSizeBytes = 1072L,
                chunkSizeBytes = 4_194_304,
                contentHashHex = "0".repeat(64),
                originalCreatedAtEpochMs = 100L,
                updatedAtEpochMs = 200L,
                isDeleted = false,
                localUri = "content://media/1",
                localPresenceState = LocalPresenceState.LOCAL_AND_BACKED_UP,
                localLastCheckedAtEpochMs = 200L
            )
            localStore.upsertFileRecord(StoredFileRecord(localOnlyFile, secretStore.getOrCreateDeviceId()))

            // Unlock existing local vault with rebuildLocalIndex = false -> MUST NOT wipe local files!
            val unlocked = bootstrapper.unlockWithPassphrase(
                config = config,
                passphrase = pass.copyOf(),
                deviceFriendlyName = "Phone",
                rebuildLocalIndex = false
            )
            assertTrue(unlocked is CipherSiloResult.Success)
            val preserved = localStore.getFileRecordById("f-local-1")
            assertNotNull("Expected locally indexed file to survive unlock", preserved)
            assertEquals("IMG_LOCAL_1.jpg", preserved!!.file.displayName)
            assertNotNull(localStore.getMainRootFolder())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun incrementalJournalFlushAndRefreshReconcilesLocalPresenceWithoutWiping() = runTest {
        val tempDir = Files.createTempDirectory("cs-refresh-").toFile()
        try {
            val storage = InMemoryStorageProvider()
            val crypto = CipherSiloCryptoEngine(TestSodiumPrimitives())
            val localStore = InMemoryVaultLocalStore()
            val secretStore = EncryptedPreferenceStore(File(tempDir, "secrets.enc"), passThroughCipher)
            val bootstrapper = VaultBootstrapper(storage, crypto, localStore, secretStore)

            val config = testConfig()
            val init = (bootstrapper.initializeNewVault(
                config = config,
                passphrase = "strong-passphrase-2026".toCharArray(),
                deviceFriendlyName = "Phone",
                initialBackupRules = listOf(
                    BackupRule("r1", BackupSourceType.MEDIASTORE_BUCKET, "DCIM/Camera", "Camera", VaultBootstrapper.MAIN_ROOT_FOLDER_ID, true, true, 1L)
                ),
                syncPreferences = SyncPreferences()
            ) as CipherSiloResult.Success).value

            val filesMap = mutableMapOf(
                "content://media/1" to "alpha-bytes".toByteArray(),
                "content://media/2" to "beta-bytes".toByteArray()
            )
            val mediaSource = object : LocalMediaSource {
                override suspend fun scanRule(rule: BackupRule): List<LocalMediaCandidate> =
                    filesMap.entries.mapIndexed { idx, (uri, bytes) ->
                        LocalMediaCandidate(uri, "IMG_${idx + 1}.jpg", "image/jpeg", bytes.size.toLong(), 100L + idx, 100L + idx, "DCIM/Camera")
                    }
                override suspend fun exists(localUri: String): Boolean = filesMap.containsKey(localUri)
                override fun openInputStream(localUri: String): InputStream = ByteArrayInputStream(filesMap.getValue(localUri))
            }

            val deviceId = secretStore.getOrCreateDeviceId()
            val pipeline = BackupPipelineEngine(
                storage = storage,
                crypto = crypto,
                localStore = localStore,
                mediaSource = mediaSource,
                localDeviceId = deviceId,
                deviceFriendlyName = "Phone",
                journalFlushBatchSize = 1 // flush after every upload
            )
            val report = (pipeline.runBackupCycle(init.masterKey, SyncPreferences()) as CipherSiloResult.Success).value
            assertEquals(2, report.uploadedCount)

            val repo = DefaultVaultRepository(
                storage = storage,
                crypto = crypto,
                localStore = localStore,
                secretStore = secretStore,
                localDeviceId = deviceId,
                backupPipeline = pipeline,
                masterKeyProvider = { init.masterKey }
            )

            // Delete local file #1 -> refresh must mark #1 CLOUD_ONLY and keep #2 LOCAL_AND_BACKED_UP.
            filesMap.remove("content://media/1")
            val refreshRes = repo.refreshVaultFromBucket()
            assertTrue(refreshRes is CipherSiloResult.Success)

            val allFiles = localStore.getAllFileRecordsIncludingDeleted().map { it.file }.filter { !it.isDeleted }
            assertEquals(2, allFiles.size)
            val file1 = allFiles.first { it.displayName == "IMG_1.jpg" }
            val file2 = allFiles.first { it.displayName == "IMG_2.jpg" }
            assertEquals(LocalPresenceState.CLOUD_ONLY, file1.localPresenceState)
            assertNull(file1.localUri)
            assertEquals(LocalPresenceState.LOCAL_AND_BACKED_UP, file2.localPresenceState)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
