package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.crypto.CipherSiloCryptoEngine
import com.calebms.ciphersilo.core.database.LocalKeyCipher
import com.calebms.ciphersilo.core.model.ByteRange
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CompletedPart
import com.calebms.ciphersilo.core.model.ConnectionProbeResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.ObjectListPage
import com.calebms.ciphersilo.core.model.ObjectMetadata
import com.calebms.ciphersilo.core.model.StorageProvider
import com.calebms.ciphersilo.core.model.VaultFile
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class EncryptedCloudThumbnailManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val crypto = CipherSiloCryptoEngine(TestSodiumPrimitives())

    private class FakeCipher : LocalKeyCipher {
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

    private class MapStorage(private val objects: Map<String, ByteArray>) : StorageProvider {
        var getCalls = 0
        override suspend fun probeBucket(): CipherSiloResult<ConnectionProbeResult> = error("unused")
        override suspend fun headObject(key: String): CipherSiloResult<ObjectMetadata?> = error("unused")
        override suspend fun listObjects(prefix: String, maxKeys: Int, continuationToken: String?): CipherSiloResult<ObjectListPage> = error("unused")
        override suspend fun getObject(key: String): CipherSiloResult<InputStream> {
            getCalls++
            val bytes = objects[key] ?: return CipherSiloResult.Failure(
                com.calebms.ciphersilo.core.model.CipherSiloError.StorageError.ObjectNotFound(key)
            )
            return CipherSiloResult.Success(ByteArrayInputStream(bytes))
        }
        override suspend fun getObjectRange(key: String, range: ByteRange): CipherSiloResult<InputStream> = error("unused")
        override suspend fun putObject(key: String, contentLength: Long, contentType: String, bodyProvider: () -> InputStream): CipherSiloResult<ObjectMetadata> = error("unused")
        override suspend fun initiateMultipartUpload(key: String, contentType: String): CipherSiloResult<String> = error("unused")
        override suspend fun uploadPart(key: String, uploadId: String, partNumber: Int, contentLength: Long, bodyProvider: () -> InputStream): CipherSiloResult<CompletedPart> = error("unused")
        override suspend fun completeMultipartUpload(key: String, uploadId: String, parts: List<CompletedPart>): CipherSiloResult<ObjectMetadata> = error("unused")
        override suspend fun abortMultipartUpload(key: String, uploadId: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun deleteObject(key: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun deleteObjects(keys: List<String>): CipherSiloResult<List<String>> = error("unused")
    }

    @Test
    fun cachesEncryptedAtRestAvoidsRepeatGetsAndSkipsWithoutThumbnail() = runTest {
        val cacheDir = File(tempFolder.root, "thumb_cache")
        val webpPlain = "RIFF\u0020\u0000\u0000\u0000WEBPVP8 secret-thumb".encodeToByteArray()

        crypto.generateMasterKey().use { mk ->
            val blobId = crypto.generateBlobId()
            val fileId = "f-thumb-1"
            val dek = crypto.generateFileDek()
            val wrappedDek = dek.use { fileDek ->
                (crypto.wrapFileDek(mk, fileId, blobId, fileDek) as CipherSiloResult.Success).value
            }
            val encThumb = crypto.generateFileDek().use { _ ->
                val unwrapped = (crypto.unwrapFileDek(mk, fileId, blobId, wrappedDek) as CipherSiloResult.Success).value
                unwrapped.use { fileDek ->
                    (crypto.encryptThumbnail(blobId, fileDek, webpPlain) as CipherSiloResult.Success).value
                }
            }
            val storage = MapStorage(mapOf(CryptoConstants.thumbObjectKey(blobId) to encThumb))
            val manager = EncryptedCloudThumbnailManager(
                cacheDir = cacheDir,
                localCipher = FakeCipher(),
                storage = storage,
                crypto = crypto,
                masterKeyProvider = { mk }
            )

            val noThumbFile = VaultFile(
                fileId, "main", blobId, wrappedDek, "a.jpg", "image/jpeg",
                100L, 148L, 4_194_304, "0".repeat(64), 1L, 1L, false, null,
                LocalPresenceState.CLOUD_ONLY, null, hasThumbnail = false
            )
            assertNull(manager.loadThumbnailBytes(noThumbFile))
            assertEquals(0, storage.getCalls)

            val withThumb = noThumbFile.copy(hasThumbnail = true, thumbEncryptedSizeBytes = encThumb.size.toLong())
            val first = manager.loadThumbnailBytes(withThumb)
            assertNotNull(first)
            assertArrayEquals(webpPlain, first)
            assertEquals(1, storage.getCalls)

            // Verify cached file on disk is NOT plaintext WebP.
            val diskFile = File(cacheDir, "$blobId.bin")
            assertTrue(diskFile.exists())
            assertFalse(diskFile.readBytes().decodeToString().contains("WEBP"))

            // Second read hits encrypted local cache with ZERO extra S3 GETs.
            val second = manager.loadThumbnailBytes(withThumb)
            assertArrayEquals(webpPlain, second)
            assertEquals(1, storage.getCalls)
            assertTrue(manager.cacheSizeBytes() > 0L)

            manager.clearCache()
            assertEquals(0L, manager.cacheSizeBytes())
        }
    }

    @Test
    fun skipsRemoteGetOnMeteredNetworkWhenToggleOffButServesAlreadyCachedThumbs() = runTest {
        val cacheDir = File(tempFolder.root, "thumb_cache_metered")
        val webpPlain = "RIFF\u0020\u0000\u0000\u0000WEBPVP8 cached-thumb".encodeToByteArray()

        crypto.generateMasterKey().use { mk ->
            val blobId = crypto.generateBlobId()
            val fileId = "f-thumb-metered-1"
            val wrappedDek = crypto.generateFileDek().use { fileDek ->
                (crypto.wrapFileDek(mk, fileId, blobId, fileDek) as CipherSiloResult.Success).value
            }
            val encThumb = (crypto.unwrapFileDek(mk, fileId, blobId, wrappedDek) as CipherSiloResult.Success).value.use { fileDek ->
                (crypto.encryptThumbnail(blobId, fileDek, webpPlain) as CipherSiloResult.Success).value
            }
            val storage = MapStorage(mapOf(CryptoConstants.thumbObjectKey(blobId) to encThumb))
            var allowRemote = false
            val manager = EncryptedCloudThumbnailManager(
                cacheDir = cacheDir,
                localCipher = FakeCipher(),
                storage = storage,
                crypto = crypto,
                masterKeyProvider = { mk },
                shouldFetchRemoteThumbnail = { allowRemote }
            )
            val file = VaultFile(
                fileId, "main", blobId, wrappedDek, "m.jpg", "image/jpeg",
                100L, 148L, 4_194_304, "1".repeat(64), 1L, 1L, false, null,
                LocalPresenceState.CLOUD_ONLY, null, hasThumbnail = true,
                thumbEncryptedSizeBytes = encThumb.size.toLong()
            )

            // Metered & toggle OFF -> uncached thumbnail returns null with ZERO S3 GET calls.
            assertNull(manager.loadThumbnailBytes(file))
            assertEquals(0, storage.getCalls)

            // User enables mobile-data thumbnails (or moves to Wi-Fi) -> fetches & caches locally.
            allowRemote = true
            assertArrayEquals(webpPlain, manager.loadThumbnailBytes(file))
            assertEquals(1, storage.getCalls)

            // Back on metered with toggle OFF -> already-cached thumbnail still renders with ZERO S3 GETs.
            allowRemote = false
            assertArrayEquals(webpPlain, manager.loadThumbnailBytes(file))
            assertEquals(1, storage.getCalls)
        }
    }
}
