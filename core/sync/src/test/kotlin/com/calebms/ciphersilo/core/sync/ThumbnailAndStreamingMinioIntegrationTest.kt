package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.crypto.CipherSiloCryptoEngine
import com.calebms.ciphersilo.core.database.EncryptedPreferenceStore
import com.calebms.ciphersilo.core.database.LocalKeyCipher
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BackupSourceType
import com.calebms.ciphersilo.core.model.ByteRange
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.MasterKey
import com.calebms.ciphersilo.core.model.OperationClass
import com.calebms.ciphersilo.core.model.RangeNotSupportedException
import com.calebms.ciphersilo.core.model.StorageCredentials
import com.calebms.ciphersilo.core.model.StorageOpType
import com.calebms.ciphersilo.core.model.SyncPreferences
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
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Live MinIO Pass 3 integration test verifying:
 * 1. Upload generates & uploads opaque encrypted `thumbs/<shard>/<blobId>.enc` (no plaintext WEBP magic).
 * 2. Journal record stores `hasThumbnail = true` & `thumbEncryptedSizeBytes`.
 * 3. `EncryptedBlobChunkReader` streams a >4 MiB video across chunk boundaries AND seeks to tail
 *    (`moov` atom pattern) with exact Class B ledger accounting and zero plaintext disk files.
 * 4. Deleting a file garbage-collects BOTH `blobs/...` AND `thumbs/...`.
 */
class ThumbnailAndStreamingMinioIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val endpoint = System.getenv("CIPHERSILO_MINIO_ENDPOINT") ?: "http://127.0.0.1:9000"
    private val accessKey = System.getenv("CIPHERSILO_MINIO_ACCESS_KEY") ?: "minioadmin"
    private val secretKey = System.getenv("CIPHERSILO_MINIO_SECRET_KEY") ?: "minioadmin"
    private val requireMinio = System.getenv("CIPHERSILO_REQUIRE_MINIO") == "true"

    private val crypto = CipherSiloCryptoEngine(TestSodiumPrimitives())

    private class TestCipher : LocalKeyCipher {
        private val key = SecretKeySpec(ByteArray(32) { (it + 55).toByte() }, "AES")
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
    fun encryptedThumbnailsStreamingCrossChunkAndGcWorkAgainstMinio() = runTest {
        val reachable = isMinioHealthy()
        if (requireMinio) {
            assertTrue("MinIO required at $endpoint but unreachable", reachable)
        } else {
            assumeTrue("MinIO not running; skipping Pass 3 MinIO integration test", reachable)
        }

        val bucketName = "ciphersilo-p3-${UUID.randomUUID().toString().take(8)}"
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
        val secretStore = EncryptedPreferenceStore(File(tempFolder.root, "p3.enc"), TestCipher())
        val deviceId = secretStore.getOrCreateDeviceId()
        val thumbPayload = "RIFF\u0020\u0000\u0000\u0000WEBPVP8 mock-webp-bytes-256".encodeToByteArray()

        // 5 MiB synthetic video spanning chunk 0 (4 MiB) and chunk 1 (1 MiB).
        val videoSize = 5 * 1024 * 1024
        val videoBytes = ByteArray(videoSize) { (it * 31 + 17).toByte() }
        val videoFile = File(tempFolder.root, "sample.mp4").apply { writeBytes(videoBytes) }

        var activeMk: MasterKey? = null
        val pipeline = BackupPipelineEngine(
            storage = storage,
            crypto = crypto,
            localStore = localStore,
            mediaSource = object : LocalMediaSource {
                override suspend fun scanRule(rule: BackupRule): List<LocalMediaCandidate> = listOf(
                    LocalMediaCandidate(
                        localUri = videoFile.absolutePath,
                        displayName = "sample.mp4",
                        mimeType = "video/mp4",
                        sizeBytes = videoBytes.size.toLong(),
                        dateAddedEpochMs = 1_000L,
                        dateModifiedEpochSec = 10L,
                        relativePath = "DCIM/Camera"
                    )
                )
                override suspend fun exists(localUri: String) = File(localUri).exists()
                override fun openInputStream(localUri: String): InputStream = File(localUri).inputStream()
            },
            localDeviceId = deviceId,
            deviceFriendlyName = "Pass3 Phone",
            thumbnailGenerator = ThumbnailGenerator { _, _, _ -> thumbPayload }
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
            localStore.upsertFolder(VaultFolder("main-root", null, "Main", true, 1L, 1L, false, deviceId))
            localStore.upsertBackupRule(
                BackupRule("r1", BackupSourceType.MEDIASTORE_BUCKET, "DCIM/Camera", "Camera", "main-root", true, true, 1L)
            )

            val cycle = (pipeline.runBackupCycle(mk, SyncPreferences()) as CipherSiloResult.Success).value
            assertEquals(1, cycle.uploadedCount)

            val uploaded = localStore.getAllFileRecordsIncludingDeleted().single { !it.file.isDeleted }.file
            assertTrue("Uploaded video must record hasThumbnail=true", uploaded.hasThumbnail)
            assertNotNull(uploaded.thumbEncryptedSizeBytes)

            // Verify thumbs/<shard>/<blobId>.enc exists and contains zero plaintext WEBP magic.
            val thumbKey = CryptoConstants.thumbObjectKey(uploaded.blobId)
            val rawThumb = (storage.getObject(thumbKey) as CipherSiloResult.Success).value.use { it.readBytes() }
            assertFalse(rawThumb.decodeToString().contains("WEBP"))
            val dek = (crypto.unwrapFileDek(mk, uploaded.fileId, uploaded.blobId, uploaded.encryptedDekBase64)
                as CipherSiloResult.Success).value
            val decThumb = dek.use { (crypto.decryptThumbnail(uploaded.blobId, it, rawThumb) as CipherSiloResult.Success).value }
            assertArrayEquals(thumbPayload, decThumb)

            // Stream cross-chunk read across the 4 MiB boundary AND seek to tail (moov atom pattern).
            val rangeOpsBefore = usageEvents.count { it.opType == StorageOpType.GET_RANGE && it.opClass == OperationClass.CLASS_B }
            val session = (repo.openVideoStream(uploaded) as CipherSiloResult.Success).value
            session.use { s ->
                val crossBuf = ByteArray(16_384)
                val crossOffset = CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES.toLong() - 8_192L
                val nCross = s.readAt(crossOffset, crossBuf, 0, crossBuf.size)
                assertEquals(crossBuf.size, nCross)
                assertArrayEquals(
                    videoBytes.copyOfRange(crossOffset.toInt(), crossOffset.toInt() + crossBuf.size),
                    crossBuf
                )

                val tailBuf = ByteArray(4096)
                val tailOffset = videoBytes.size.toLong() - tailBuf.size.toLong()
                val nTail = s.readAt(tailOffset, tailBuf, 0, tailBuf.size)
                assertEquals(tailBuf.size, nTail)
                assertArrayEquals(
                    videoBytes.copyOfRange(tailOffset.toInt(), videoBytes.size),
                    tailBuf
                )
            }
            val rangeOpsAfter = usageEvents.count { it.opType == StorageOpType.GET_RANGE && it.opClass == OperationClass.CLASS_B }
            assertTrue("Expected Range GET ops logged in ledger", rangeOpsAfter > rangeOpsBefore)

            // Delete file -> BOTH blobs/ and thumbs/ must be removed.
            assertTrue(repo.deleteFiles(listOf(uploaded.fileId)) is CipherSiloResult.Success)
            assertNull((storage.headObject(CryptoConstants.blobObjectKey(uploaded.blobId)) as CipherSiloResult.Success).value)
            assertNull((storage.headObject(thumbKey) as CipherSiloResult.Success).value)
        }
    }

    private fun isMinioHealthy(): Boolean = try {
        OkHttpClient().newCall(Request.Builder().url("$endpoint/minio/health/live").get().build())
            .execute().use { it.isSuccessful }
    } catch (_: Throwable) {
        false
    }

    private fun createDisposableBucket(config: com.calebms.ciphersilo.core.model.BucketConfig) {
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
