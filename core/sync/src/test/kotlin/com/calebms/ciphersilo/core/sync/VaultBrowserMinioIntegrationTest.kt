package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.crypto.CipherSiloCryptoEngine
import com.calebms.ciphersilo.core.database.EncryptedPreferenceStore
import com.calebms.ciphersilo.core.database.LocalKeyCipher
import com.calebms.ciphersilo.core.model.BucketConfig
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.MasterKey
import com.calebms.ciphersilo.core.model.OperationClass
import com.calebms.ciphersilo.core.model.StorageCredentials
import com.calebms.ciphersilo.core.model.StorageOpType
import com.calebms.ciphersilo.core.model.UsageLedgerEvent
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import com.calebms.ciphersilo.core.storage.AwsSigV4Signer
import com.calebms.ciphersilo.core.storage.OkHttpS3StorageProvider
import com.calebms.ciphersilo.core.storage.ProviderPresets
import com.calebms.ciphersilo.core.storage.S3UrlBuilder
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Live MinIO M6 exit-gate test verifying:
 * 1. Zero plaintext filenames or folder names exist in MinIO object keys or raw bytes.
 * 2. Renaming a virtual folder triggers ZERO blob re-uploads.
 * 3. Cloud-only download decrypts bit-identically.
 * 4. Deleting a folder reports exact warning summary, protects Main root, and removes unreferenced blobs.
 * 5. Local index repair rebuilds state cleanly from MinIO.
 */
class VaultBrowserMinioIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val endpoint = System.getenv("CIPHERSILO_MINIO_ENDPOINT") ?: "http://127.0.0.1:9000"
    private val accessKey = System.getenv("CIPHERSILO_MINIO_ACCESS_KEY") ?: "minioadmin"
    private val secretKey = System.getenv("CIPHERSILO_MINIO_SECRET_KEY") ?: "minioadmin"
    private val requireMinio = System.getenv("CIPHERSILO_REQUIRE_MINIO") == "true"

    private val crypto = CipherSiloCryptoEngine(TestSodiumPrimitives())

    private class TestCipher : LocalKeyCipher {
        private val key = SecretKeySpec(ByteArray(32) { (it + 33).toByte() }, "AES")
        private val rng = SecureRandom()
        override fun encrypt(plaintext: ByteArray): ByteArray {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            return iv + cipher.doFinal(plaintext)
        }
        override fun decrypt(ciphertext: ByteArray): ByteArray {
            val iv = ciphertext.copyOfRange(0, 12)
            val body = ciphertext.copyOfRange(12, ciphertext.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            return cipher.doFinal(body)
        }
    }

    @Test
    fun zeroPlaintextRenameNoReuploadDownloadDeleteSummaryAndRepairAgainstMinio() = runTest {
        val reachable = isMinioHealthy()
        if (requireMinio) {
            assertTrue("MinIO required at $endpoint but unreachable", reachable)
        } else {
            assumeTrue("MinIO not running; skipping M6 vault browser integration test", reachable)
        }

        val bucketName = "ciphersilo-m6-${UUID.randomUUID().toString().take(8)}"
        val config = ProviderPresets.customS3(
            endpointUrl = endpoint,
            bucketName = bucketName,
            region = "us-east-1",
            credentials = StorageCredentials(accessKey, secretKey)
        )
        createDisposableBucket(config)

        val usageEvents = mutableListOf<UsageLedgerEvent>()
        val storage = OkHttpS3StorageProvider(config = config, onUsageEvent = { usageEvents.add(it) })
        val localStore = InMemoryVaultLocalStore()
        val secretStore = EncryptedPreferenceStore(File(tempFolder.root, "m6.enc"), TestCipher())
        val deviceId = secretStore.getOrCreateDeviceId()
        var activeMk: MasterKey? = null
        val pipeline = BackupPipelineEngine(
            storage = storage,
            crypto = crypto,
            localStore = localStore,
            mediaSource = object : LocalMediaSource {
                override suspend fun scanRule(rule: com.calebms.ciphersilo.core.model.BackupRule) = emptyList<LocalMediaCandidate>()
                override suspend fun exists(localUri: String) = false
                override fun openInputStream(localUri: String): InputStream = error("unused")
            },
            localDeviceId = deviceId,
            deviceFriendlyName = "M6 Phone"
        )
        val repo = DefaultVaultRepository(
            storage = storage,
            crypto = crypto,
            localStore = localStore,
            secretStore = secretStore,
            localDeviceId = deviceId,
            backupPipeline = pipeline,
            masterKeyProvider = { activeMk }
        )

        crypto.generateMasterKey().use { mk ->
            activeMk = mk
            val main = VaultFolder("main-root", null, "Main", isMainRoot = true, 1_000L, 1_000L, false, deviceId)
            localStore.upsertFolder(main)
            val journal = JournalSyncEngine(storage, crypto, localStore, deviceId)
            journal.recordLocalFolderMutation(main)
            journal.flushPendingJournal(mk)

            // 1. Create folder "Family Photos" and upload 2 encrypted files.
            val familyFolder = (repo.createFolder("main-root", "Family Photos") as CipherSiloResult.Success).value
            val photoPlain = "Beach sunset bytes 2026".encodeToByteArray()
            val taxPlain = "Confidential tax document content!".encodeToByteArray()

            val photoBlobId = uploadEncryptedFile(storage, mk, journal, "f-photo", familyFolder.folderId, "vacation_2026.jpg", "image/jpeg", photoPlain)
            uploadEncryptedFile(storage, mk, journal, "f-tax", "main-root", "secret_tax.pdf", "application/pdf", taxPlain)
            journal.flushPendingJournal(mk)

            // 2. Assert ZERO plaintext filenames or folder names in MinIO keys or raw bytes!
            val allObjects = (storage.listObjects(prefix = "") as CipherSiloResult.Success).value.objects
            assertTrue(allObjects.isNotEmpty())
            for (obj in allObjects) {
                val raw = (storage.getObject(obj.key) as CipherSiloResult.Success).value
                    .use { it.readBytes().toString(StandardCharsets.ISO_8859_1) }
                for (secret in listOf("Family Photos", "vacation_2026", "secret_tax", ".jpg", ".pdf")) {
                    assertFalse("Key leaked $secret: ${obj.key}", obj.key.contains(secret))
                    assertFalse("Object body leaked $secret in ${obj.key}", raw.contains(secret))
                }
            }

            // 3. Rename virtual folder -> ZERO blob PUTs!
            val putOpsBeforeRename = usageEvents.count { it.opType == StorageOpType.PUT_OBJECT && it.opClass == OperationClass.CLASS_A }
            val renamed = (repo.renameFolder(familyFolder.folderId, "Summer 2026") as CipherSiloResult.Success).value
            assertEquals("Summer 2026", renamed.name)
            val putOpsAfterRename = usageEvents.count { it.opType == StorageOpType.PUT_OBJECT && it.opClass == OperationClass.CLASS_A }
            // Only ONE PUT (the tiny journal batch), ZERO blob re-uploads!
            assertEquals(putOpsBeforeRename + 1, putOpsAfterRename)

            // 4. Download & decrypt cloud-only file bit-identically.
            val decOut = ByteArrayOutputStream()
            val decLen = (repo.downloadAndDecryptFile("f-tax", decOut) as CipherSiloResult.Success).value
            assertEquals(taxPlain.size.toLong(), decLen)
            assertArrayEquals(taxPlain, decOut.toByteArray())

            // 5. Folder deletion warning summary + Main root protection + unreferenced blob cleanup.
            assertEquals(
                CipherSiloError.VaultError.CannotDeleteMainRoot,
                repo.summarizeFolderDeletion("main-root").errorOrNull()
            )
            val summary = (repo.summarizeFolderDeletion(familyFolder.folderId) as CipherSiloResult.Success).value
            assertEquals("Summer 2026", summary.folderName)
            assertEquals(0, summary.nestedFolderCount)
            assertEquals(1, summary.fileCount)
            assertEquals(photoPlain.size.toLong(), summary.totalPlainSizeBytes)

            assertTrue(repo.deleteFolder(familyFolder.folderId) is CipherSiloResult.Success)
            assertNull(
                (storage.headObject(CryptoConstants.blobObjectKey(photoBlobId)) as CipherSiloResult.Success).value
            )

            // 6. Repair tool rebuilds local index cleanly from MinIO.
            assertTrue(repo.rebuildLocalIndexFromBucket() is CipherSiloResult.Success)
            assertNotNull(localStore.getMainRootFolder())
            val remainingActive = localStore.getAllFileRecordsIncludingDeleted().filter { !it.file.isDeleted }
            assertEquals(1, remainingActive.size)
            assertEquals("secret_tax.pdf", remainingActive.first().file.displayName)
        }
    }

    private suspend fun uploadEncryptedFile(
        storage: OkHttpS3StorageProvider,
        mk: MasterKey,
        journal: JournalSyncEngine,
        fileId: String,
        folderId: String,
        name: String,
        mime: String,
        plainBytes: ByteArray
    ): String {
        val blobId = crypto.generateBlobId()
        val dek = crypto.generateFileDek()
        return dek.use { fileDek ->
            val encOut = ByteArrayOutputStream()
            val encMeta = (crypto.encryptBlobStream(blobId, fileDek, ByteArrayInputStream(plainBytes), encOut)
                as CipherSiloResult.Success).value
            val encBytes = encOut.toByteArray()
            assertTrue(
                storage.putObject(CryptoConstants.blobObjectKey(blobId), encBytes.size.toLong()) {
                    ByteArrayInputStream(encBytes)
                } is CipherSiloResult.Success
            )
            val wrappedDek = (crypto.wrapFileDek(mk, fileId, blobId, fileDek) as CipherSiloResult.Success).value
            journal.recordLocalFileMutation(
                VaultFile(
                    fileId = fileId,
                    folderId = folderId,
                    blobId = blobId,
                    encryptedDekBase64 = wrappedDek,
                    displayName = name,
                    mimeType = mime,
                    plainSizeBytes = encMeta.plainSizeBytes,
                    encryptedSizeBytes = encMeta.encryptedSizeBytes,
                    chunkSizeBytes = CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES,
                    contentHashHex = encMeta.blake3HashHex,
                    originalCreatedAtEpochMs = 2_000L,
                    updatedAtEpochMs = 2_000L,
                    isDeleted = false,
                    localUri = null,
                    localPresenceState = LocalPresenceState.CLOUD_ONLY,
                    localLastCheckedAtEpochMs = null
                )
            )
            blobId
        }
    }

    private fun isMinioHealthy(): Boolean = try {
        OkHttpClient().newCall(Request.Builder().url("$endpoint/minio/health/live").get().build())
            .execute().use { it.isSuccessful }
    } catch (_: Throwable) {
        false
    }

    private fun createDisposableBucket(config: BucketConfig) {
        val built = S3UrlBuilder.buildUrl(config, key = null)
        val signed = AwsSigV4Signer.sign(
            method = "PUT",
            canonicalUriPath = built.canonicalPath,
            queryParams = emptyList(),
            headersToSign = mapOf("host" to built.hostHeader),
            payloadHashHex = AwsSigV4Signer.EMPTY_PAYLOAD_SHA256,
            credentials = config.credentials,
            region = config.region,
            timestampUtc = Instant.now()
        )
        val req = Request.Builder()
            .url(built.fullUrl)
            .header("Host", built.hostHeader)
            .header("x-amz-date", signed.amzDate)
            .header("x-amz-content-sha256", signed.contentSha256)
            .header("Authorization", signed.authorization)
            .put(ByteArray(0).toRequestBody())
            .build()
        OkHttpClient().newCall(req).execute().use { resp ->
            assertTrue("Bucket creation failed HTTP ${resp.code}", resp.isSuccessful)
        }
    }
}
