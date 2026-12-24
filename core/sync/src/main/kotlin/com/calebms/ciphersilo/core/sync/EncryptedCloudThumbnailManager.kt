package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.database.LocalKeyCipher
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CloudThumbnailSource
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.CryptoEngine
import com.calebms.ciphersilo.core.model.MasterKey
import com.calebms.ciphersilo.core.model.StorageProvider
import com.calebms.ciphersilo.core.model.VaultFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Lazy cloud thumbnail fetcher with an encrypted-at-rest LRU disk cache (`cacheDir/thumb_cache`).
 *
 * Security & bandwidth invariants:
 * - Zero plaintext thumbnail images ever rest on disk (encrypted via Android Keystore AES-256-GCM).
 * - Bounded `50 MiB` LRU disk cap; oldest entries are evicted automatically.
 * - Max `4` concurrent S3 `GET thumbs/` fetches; respects coroutine cancellation on scroll-off.
 */
class EncryptedCloudThumbnailManager(
    private val cacheDir: File,
    private val localCipher: LocalKeyCipher,
    private val storage: StorageProvider,
    private val crypto: CryptoEngine,
    private val masterKeyProvider: () -> MasterKey?,
    private val maxCacheBytes: Long = DEFAULT_MAX_CACHE_BYTES,
    maxConcurrentFetches: Int = DEFAULT_MAX_CONCURRENT_FETCHES,
    private val shouldFetchRemoteThumbnail: () -> Boolean = { true }
) : CloudThumbnailSource {

    private val fetchSemaphore = Semaphore(maxConcurrentFetches)
    private val cacheLock = Any()

    override suspend fun loadThumbnailBytes(file: VaultFile): ByteArray? = withContext(Dispatchers.IO) {
        if (!file.hasThumbnail) return@withContext null

        val cachedFile = File(cacheDir, "${file.blobId}.bin")
        // 1. Check encrypted local cache first (zero Class B S3 ops on vault reopen!).
        synchronized(cacheLock) {
            if (cachedFile.exists() && cachedFile.isFile) {
                try {
                    val encrypted = cachedFile.readBytes()
                    val plain = localCipher.decrypt(encrypted)
                    cachedFile.setLastModified(System.currentTimeMillis())
                    return@withContext plain
                } catch (_: Throwable) {
                    runCatching { cachedFile.delete() }
                }
            }
        }

        // 2. Respect metered-network preference before touching S3 (local cache above still works!).
        if (!shouldFetchRemoteThumbnail()) return@withContext null

        // 3. Fetch lazily from S3 under bounded concurrency.
        fetchSemaphore.withPermit {
            val mk = masterKeyProvider() ?: return@withPermit null
            val dek = when (
                val unwrapped = crypto.unwrapFileDek(mk, file.fileId, file.blobId, file.encryptedDekBase64)
            ) {
                is CipherSiloResult.Success -> unwrapped.value
                is CipherSiloResult.Failure -> return@withPermit null
            }

            try {
                dek.use { fileDek ->
                    val stream = when (val get = storage.getObject(CryptoConstants.thumbObjectKey(file.blobId))) {
                        is CipherSiloResult.Success -> get.value
                        is CipherSiloResult.Failure -> return@withPermit null
                    }
                    val encryptedRemote = stream.use { it.readBytes() }
                    val decryptedWebp = when (
                        val dec = crypto.decryptThumbnail(file.blobId, fileDek, encryptedRemote)
                    ) {
                        is CipherSiloResult.Success -> dec.value
                        is CipherSiloResult.Failure -> return@withPermit null
                    }

                    // Persist encrypted copy under Android Keystore AES-256-GCM.
                    synchronized(cacheLock) {
                        runCatching {
                            cacheDir.mkdirs()
                            val reEncrypted = localCipher.encrypt(decryptedWebp)
                            val tmp = File(cacheDir, "${file.blobId}.tmp")
                            tmp.writeBytes(reEncrypted)
                            if (!tmp.renameTo(cachedFile)) {
                                cachedFile.writeBytes(reEncrypted)
                                tmp.delete()
                            }
                            evictIfNeededLocked()
                        }
                    }
                    decryptedWebp
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        }
    }

    override fun clearCache() {
        synchronized(cacheLock) {
            if (!cacheDir.exists()) return
            cacheDir.listFiles()?.forEach { entry ->
                runCatching { entry.deleteRecursively() }
            }
        }
    }

    override fun cacheSizeBytes(): Long = synchronized(cacheLock) {
        if (!cacheDir.exists()) return 0L
        cacheDir.listFiles()
            ?.filter { it.isFile }
            ?.sumOf { it.length() }
            ?: 0L
    }

    private fun evictIfNeededLocked() {
        val files = cacheDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".bin") }
            ?.sortedBy { it.lastModified() }
            ?: return
        var totalBytes = files.sumOf { it.length() }
        for (candidate in files) {
            if (totalBytes <= maxCacheBytes) break
            val len = candidate.length()
            if (runCatching { candidate.delete() }.getOrDefault(false)) {
                totalBytes -= len
            }
        }
    }

    companion object {
        const val THUMB_CACHE_DIR_NAME = "thumb_cache"
        const val DEFAULT_MAX_CACHE_BYTES = 50L * 1024L * 1024L
        const val DEFAULT_MAX_CONCURRENT_FETCHES = 4
    }
}
