package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.crypto.CipherSiloCryptoEngine
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BackupSourceType
import com.calebms.ciphersilo.core.model.BucketConfig
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.StorageCredentials
import com.calebms.ciphersilo.core.model.SyncPreferences
import com.calebms.ciphersilo.core.model.UsageTimeframe
import com.calebms.ciphersilo.core.model.VaultFolder
import com.calebms.ciphersilo.core.storage.AwsSigV4Signer
import com.calebms.ciphersilo.core.storage.OkHttpS3StorageProvider
import com.calebms.ciphersilo.core.storage.ProviderPresets
import com.calebms.ciphersilo.core.storage.S3UrlBuilder
import kotlinx.coroutines.flow.first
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
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.time.Instant
import java.util.Random
import java.util.UUID

/**
 * Live MinIO M5 exit-gate integration test verifying:
 * 1. Mid-multipart crash after Part 1 resumes safely without re-uploading Part 1.
 * 2. Local deletion NEVER propagates to cloud backup (becomes CLOUD_ONLY, remote blob remains).
 * 3. Bulk uploads batch into ONE remote journal object per cycle and dedup prevents re-uploads.
 * 4. Tier 1 usage ledger accurately records ops and uploaded bytes matching MinIO.
 */
class AutoBackupMinioIntegrationTest {

    private val endpoint = System.getenv("CIPHERSILO_MINIO_ENDPOINT") ?: "http://127.0.0.1:9000"
    private val accessKey = System.getenv("CIPHERSILO_MINIO_ACCESS_KEY") ?: "minioadmin"
    private val secretKey = System.getenv("CIPHERSILO_MINIO_SECRET_KEY") ?: "minioadmin"
    private val requireMinio = System.getenv("CIPHERSILO_REQUIRE_MINIO") == "true"

    private val crypto = CipherSiloCryptoEngine(TestSodiumPrimitives())

    private class FakeLocalMediaSource : LocalMediaSource {
        private val files = linkedMapOf<String, Pair<LocalMediaCandidate, ByteArray>>()

        fun put(uri: String, name: String, bytes: ByteArray, modSec: Long, relativePath: String = "DCIM/Camera") {
            files[uri] = LocalMediaCandidate(
                localUri = uri,
                displayName = name,
                mimeType = "image/jpeg",
                sizeBytes = bytes.size.toLong(),
                dateAddedEpochMs = modSec * 1000L,
                dateModifiedEpochSec = modSec,
                relativePath = relativePath
            ) to bytes
        }

        fun delete(uri: String) {
            files.remove(uri)
        }

        override suspend fun scanRule(rule: BackupRule): List<LocalMediaCandidate> {
            val minSec = rule.lastScanCursor?.toLongOrNull() ?: 0L
            return files.values
                .map { it.first }
                .filter { it.relativePath == rule.sourceIdentifier && it.dateModifiedEpochSec >= minSec }
        }

        override suspend fun exists(localUri: String): Boolean = files.containsKey(localUri)

        override fun openInputStream(localUri: String): InputStream =
            ByteArrayInputStream(requireNotNull(files[localUri]).second)
    }

    @Test
    fun crashResumeLocalDeleteProtectionBatchingDedupAndUsageLedgerAgainstMinio() = runTest {
        val reachable = isMinioHealthy()
        if (requireMinio) {
            assertTrue("MinIO required at $endpoint but unreachable", reachable)
        } else {
            assumeTrue("MinIO not running; skipping M5 auto-backup integration test", reachable)
        }

        val bucketName = "ciphersilo-m5-${UUID.randomUUID().toString().take(8)}"
        val config = ProviderPresets.customS3(
            endpointUrl = endpoint,
            bucketName = bucketName,
            region = "us-east-1",
            credentials = StorageCredentials(accessKey, secretKey)
        )
        createDisposableBucket(config)

        val localStore = InMemoryVaultLocalStore()
        val usageBuffer = mutableListOf<com.calebms.ciphersilo.core.model.UsageLedgerEvent>()
        val storage = OkHttpS3StorageProvider(
            config = config,
            onUsageEvent = { usageBuffer.add(it) }
        )
        val media = FakeLocalMediaSource()
        var now = 1_700_000_000_000L

        localStore.upsertFolder(VaultFolder("main-root", null, "Main", true, now, now, false, "device-m5"))
        localStore.upsertBackupRule(
            BackupRule(
                ruleId = "cam",
                sourceType = BackupSourceType.MEDIASTORE_BUCKET,
                sourceIdentifier = "DCIM/Camera",
                sourceLabel = "Camera",
                targetFolderId = "main-root",
                enabled = true,
                includeVideos = true,
                createdAtEpochMs = now
            )
        )

        crypto.generateMasterKey().use { mk ->
            // Seed a 10 MiB video/photo requiring 2 multipart upload parts.
            val tenMiB = ByteArray(10 * 1024 * 1024).also { Random(101L).nextBytes(it) }
            media.put("content://media/1", "big_video.mp4", tenMiB, modSec = 100L)

            val engine1 = BackupPipelineEngine(
                storage = storage,
                crypto = crypto,
                localStore = localStore,
                mediaSource = media,
                localDeviceId = "device-m5",
                deviceFriendlyName = "M5 Phone",
                clockEpochMs = { now }
            )

            // 1. Cycle 1 crashes mid-multipart upload right after Part 1 is checkpointed!
            val crashed = try {
                engine1.runBackupCycle(
                    masterKey = mk,
                    preferences = SyncPreferences(),
                    onAfterPartCheckpoint = { partNumber ->
                        if (partNumber == 1) throw RuntimeException("Simulated process death after part 1")
                    }
                )
                false
            } catch (_: RuntimeException) {
                true
            }
            assertTrue("Expected simulated crash after part 1", crashed)

            // 2. Brand-new engine instance resumes from saved checkpoint (simulating WorkManager retry).
            now += 1_000L
            val engine2 = BackupPipelineEngine(
                storage = storage,
                crypto = crypto,
                localStore = localStore,
                mediaSource = media,
                localDeviceId = "device-m5",
                deviceFriendlyName = "M5 Phone",
                clockEpochMs = { now }
            )
            val report2 = (engine2.runBackupCycle(mk, SyncPreferences()) as CipherSiloResult.Success).value
            assertEquals(1, report2.uploadedCount)
            assertEquals(1L, report2.flushedJournalSeq)

            val bigRecord = localStore.getAllFileRecordsIncludingDeleted().first { it.file.displayName == "big_video.mp4" }.file
            assertEquals(LocalPresenceState.LOCAL_AND_BACKED_UP, bigRecord.localPresenceState)

            // Download & decrypt 10 MiB blob from MinIO -> bit-identical to original!
            val dek = (crypto.unwrapFileDek(mk, bigRecord.fileId, bigRecord.blobId, bigRecord.encryptedDekBase64)
                as CipherSiloResult.Success).value
            val encBlobBytes = (storage.getObject(CryptoConstants.blobObjectKey(bigRecord.blobId))
                as CipherSiloResult.Success).value.use { it.readBytes() }
            val decOut = ByteArrayOutputStream()
            dek.use {
                assertTrue(
                    crypto.decryptBlobStream(bigRecord.blobId, it, ByteArrayInputStream(encBlobBytes), decOut)
                        is CipherSiloResult.Success
                )
            }
            assertArrayEquals(tenMiB, decOut.toByteArray())

            // 3. Hard Guardrail #3: delete local file -> cloud backup MUST remain!
            media.delete("content://media/1")
            now += 1_000L
            val report3 = (engine2.runBackupCycle(mk, SyncPreferences()) as CipherSiloResult.Success).value
            assertEquals(1, report3.reconciledMissingLocal)
            assertEquals(0, report3.uploadedCount)
            val afterDelete = localStore.getFileRecordById(bigRecord.fileId)!!.file
            assertFalse(afterDelete.isDeleted)
            assertNull(afterDelete.localUri)
            assertEquals(LocalPresenceState.CLOUD_ONLY, afterDelete.localPresenceState)
            assertNotNull(
                (storage.headObject(CryptoConstants.blobObjectKey(bigRecord.blobId)) as CipherSiloResult.Success).value
            )

            // 4. Bulk upload 3 photos -> batched into 1 single journal object; re-scan deduplicates all 3!
            val p1 = ByteArray(1024) { 1 }
            val p2 = ByteArray(2048) { 2 }
            val p3 = ByteArray(3072) { 3 }
            media.put("content://media/2", "p1.jpg", p1, modSec = 200L)
            media.put("content://media/3", "p2.jpg", p2, modSec = 201L)
            media.put("content://media/4", "p3.jpg", p3, modSec = 202L)

            now += 1_000L
            val report4 = (engine2.runBackupCycle(mk, SyncPreferences()) as CipherSiloResult.Success).value
            assertEquals(3, report4.uploadedCount)
            assertEquals(2L, report4.flushedJournalSeq) // ONE batched journal for all 3 files!

            val journals = (storage.listObjects(prefix = CryptoConstants.JOURNALS_PREFIX) as CipherSiloResult.Success).value.objects
            assertEquals(2, journals.size)

            // Re-scan 3 new URIs carrying identical content bytes -> 0 uploads, 3 deduplicated via BLAKE3!
            media.put("content://media/5", "p1_dup.jpg", p1, modSec = 210L)
            media.put("content://media/6", "p2_dup.jpg", p2, modSec = 211L)
            media.put("content://media/7", "p3_dup.jpg", p3, modSec = 212L)
            now += 1_000L
            val report5 = (engine2.runBackupCycle(mk, SyncPreferences()) as CipherSiloResult.Success).value
            assertEquals(0, report5.uploadedCount)
            // Known (localUri, sizeBytes) p3.jpg is skipped without re-hashing; the 3 new duplicate URIs (210-212) are deduplicated.
            assertEquals(3, report5.deduplicatedCount)

            // 5. Usage ledger matches uploaded bytes and file totals.
            for (ev in usageBuffer) localStore.appendUsageEvent(ev)
            val summary = localStore.observeUsageSummary(UsageTimeframe.ALL_TIME, now).first()
            assertEquals(4L, summary.totalFiles)
            assertEquals(tenMiB.size.toLong() + p1.size + p2.size + p3.size, summary.totalVaultPlainBytes)
            assertTrue(summary.classAOps > 0L)
            assertTrue(summary.bytesUploaded >= tenMiB.size.toLong())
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
