package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.crypto.CipherSiloCryptoEngine
import com.calebms.ciphersilo.core.database.EncryptedPreferenceStore
import com.calebms.ciphersilo.core.database.LocalKeyCipher
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BackupSourceType
import com.calebms.ciphersilo.core.model.BucketConfig
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.StorageCredentials
import com.calebms.ciphersilo.core.model.SyncPreferences
import com.calebms.ciphersilo.core.model.VaultFile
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
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Live MinIO M4 exit-gate test:
 * Init vault -> upload encrypted blob -> wipe app data -> reconnect -> unlock with passphrase
 * AND unlock with 24-word BIP39 recovery key -> decrypt sample blob bit-identically.
 */
class VaultGateMinioIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val endpoint = System.getenv("CIPHERSILO_MINIO_ENDPOINT") ?: "http://127.0.0.1:9000"
    private val accessKey = System.getenv("CIPHERSILO_MINIO_ACCESS_KEY") ?: "minioadmin"
    private val secretKey = System.getenv("CIPHERSILO_MINIO_SECRET_KEY") ?: "minioadmin"
    private val requireMinio = System.getenv("CIPHERSILO_REQUIRE_MINIO") == "true"

    private val crypto = CipherSiloCryptoEngine(TestSodiumPrimitives())

    private class TestAesCipher : LocalKeyCipher {
        private val key = SecretKeySpec(ByteArray(32) { (it + 19).toByte() }, "AES")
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
    fun initWipeReconnectUnlockViaPassphraseAndRecoveryKeyAgainstMinio() = runTest {
        val reachable = isMinioHealthy()
        if (requireMinio) {
            assertTrue("MinIO required at $endpoint but unreachable", reachable)
        } else {
            assumeTrue("MinIO not running; skipping M4 vault gate integration test", reachable)
        }

        val bucketName = "ciphersilo-m4-${UUID.randomUUID().toString().take(8)}"
        val config = ProviderPresets.customS3(
            endpointUrl = endpoint,
            bucketName = bucketName,
            region = "us-east-1",
            credentials = StorageCredentials(accessKey, secretKey)
        )
        createDisposableBucket(config)

        val storage = OkHttpS3StorageProvider(config = config)
        val deviceAStore = InMemoryVaultLocalStore()
        val deviceAPrefs = EncryptedPreferenceStore(File(tempFolder.root, "devA.enc"), TestAesCipher())
        val bootstrapperA = VaultBootstrapper(storage, crypto, deviceAStore, deviceAPrefs)

        // 1. Empty bucket probe -> no vault.json.
        val initialProbe = (bootstrapperA.probeBucket() as CipherSiloResult.Success).value
        assertFalse(initialProbe.existingVaultDetected)

        // 2. Initialize new vault.
        val passphrase = "correct-vault-passphrase-2026!".toCharArray()
        val defaultRule = BackupRule(
            ruleId = "camera-rule",
            sourceType = BackupSourceType.MEDIASTORE_BUCKET,
            sourceIdentifier = "DCIM/Camera",
            sourceLabel = "Camera",
            targetFolderId = VaultBootstrapper.MAIN_ROOT_FOLDER_ID,
            enabled = true,
            includeVideos = true,
            createdAtEpochMs = 1_700_000_000_000L
        )
        val initOutcome = (bootstrapperA.initializeNewVault(
            config = config,
            passphrase = passphrase,
            deviceFriendlyName = "Phone A",
            initialBackupRules = listOf(defaultRule),
            syncPreferences = SyncPreferences()
        ) as CipherSiloResult.Success).value
        val recoveryWords = initOutcome.recoveryMnemonicWords
        assertEquals(24, recoveryWords.size)

        // 3. Encrypt & upload a real CSL1 blob + journal entry.
        val samplePlain = "CipherSilo M4 MinIO round-trip payload!".encodeToByteArray()
        val blobId = crypto.generateBlobId()
        val blobKey = CryptoConstants.blobObjectKey(blobId)
        val fileId = "sample-file-1"
        val fileDek = crypto.generateFileDek()
        val encOut = ByteArrayOutputStream()
        val encMeta = (crypto.encryptBlobStream(blobId, fileDek, ByteArrayInputStream(samplePlain), encOut)
            as CipherSiloResult.Success).value
        val encBytes = encOut.toByteArray()
        assertTrue(
            storage.putObject(blobKey, encBytes.size.toLong()) { ByteArrayInputStream(encBytes) }
                is CipherSiloResult.Success
        )
        val wrappedDek = (crypto.wrapFileDek(initOutcome.masterKey, fileId, blobId, fileDek)
            as CipherSiloResult.Success).value
        fileDek.close()

        val syncEngineA = JournalSyncEngine(storage, crypto, deviceAStore, deviceAPrefs.getOrCreateDeviceId())
        syncEngineA.recordLocalFileMutation(
            VaultFile(
                fileId = fileId,
                folderId = VaultBootstrapper.MAIN_ROOT_FOLDER_ID,
                blobId = blobId,
                encryptedDekBase64 = wrappedDek,
                displayName = "m4_sample.txt",
                mimeType = "text/plain",
                plainSizeBytes = encMeta.plainSizeBytes,
                encryptedSizeBytes = encMeta.encryptedSizeBytes,
                chunkSizeBytes = CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES,
                contentHashHex = encMeta.blake3HashHex,
                originalCreatedAtEpochMs = 1_700_000_001_000L,
                updatedAtEpochMs = 1_700_000_001_000L,
                isDeleted = false,
                localUri = null,
                localPresenceState = LocalPresenceState.CLOUD_ONLY,
                localLastCheckedAtEpochMs = null
            )
        )
        assertTrue(syncEngineA.flushPendingJournal(initOutcome.masterKey) is CipherSiloResult.Success)
        initOutcome.masterKey.close()

        // 4. Attempting to re-initialize MUST fail with AlreadyExists (never overwrite vault.json).
        val overwriteAttempt = bootstrapperA.initializeNewVault(
            config = config,
            passphrase = "other-passphrase!".toCharArray(),
            deviceFriendlyName = "Rogue",
            initialBackupRules = emptyList(),
            syncPreferences = SyncPreferences()
        )
        assertEquals(CipherSiloError.VaultError.AlreadyExists, overwriteAttempt.errorOrNull())

        // 5. Wipe app data #1 -> reconnect -> wrong passphrase fails -> unlock via passphrase succeeds!
        val deviceBStore = InMemoryVaultLocalStore()
        val deviceBPrefs = EncryptedPreferenceStore(File(tempFolder.root, "devB.enc"), TestAesCipher())
        val bootstrapperB = VaultBootstrapper(storage, crypto, deviceBStore, deviceBPrefs)

        val existingProbe = (bootstrapperB.probeBucket() as CipherSiloResult.Success).value
        assertTrue(existingProbe.existingVaultDetected)
        assertEquals(initOutcome.summary.vaultId, existingProbe.vaultEnvelopeSummary?.vaultId)

        assertEquals(
            CipherSiloError.CryptoError.WrongPassphraseOrKey,
            bootstrapperB.unlockWithPassphrase(config, "wrong-pass".toCharArray(), "Phone B").errorOrNull()
        )

        val unlockPass = (bootstrapperB.unlockWithPassphrase(config, passphrase, "Phone B")
            as CipherSiloResult.Success).value
        unlockPass.masterKey.use { mk ->
            assertNotNull(deviceBStore.getMainRootFolder())
            val restored = deviceBStore.getFileRecordById(fileId)!!.file
            assertEquals("m4_sample.txt", restored.displayName)
            val decrypted = downloadAndDecrypt(storage, mk, restored)
            assertArrayEquals(samplePlain, decrypted)
        }

        // 6. Wipe app data #2 -> unlock via 24-word BIP39 recovery key succeeds!
        val deviceCStore = InMemoryVaultLocalStore()
        val deviceCPrefs = EncryptedPreferenceStore(File(tempFolder.root, "devC.enc"), TestAesCipher())
        val bootstrapperC = VaultBootstrapper(storage, crypto, deviceCStore, deviceCPrefs)

        val unlockRecovery = (bootstrapperC.unlockWithRecoveryKey(config, recoveryWords, "Phone C")
            as CipherSiloResult.Success).value
        unlockRecovery.masterKey.use { mk ->
            assertNotNull(deviceCStore.getMainRootFolder())
            val restored = deviceCStore.getFileRecordById(fileId)!!.file
            val decrypted = downloadAndDecrypt(storage, mk, restored)
            assertArrayEquals(samplePlain, decrypted)
        }
    }

    private suspend fun downloadAndDecrypt(
        storage: OkHttpS3StorageProvider,
        mk: com.calebms.ciphersilo.core.model.MasterKey,
        file: VaultFile
    ): ByteArray {
        val dek = (crypto.unwrapFileDek(mk, file.fileId, file.blobId, file.encryptedDekBase64)
            as CipherSiloResult.Success).value
        return dek.use {
            val encBytes = (storage.getObject(CryptoConstants.blobObjectKey(file.blobId))
                as CipherSiloResult.Success).value.use { stream -> stream.readBytes() }
            val out = ByteArrayOutputStream()
            assertTrue(
                crypto.decryptBlobStream(file.blobId, it, ByteArrayInputStream(encBytes), out)
                    is CipherSiloResult.Success
            )
            out.toByteArray()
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
