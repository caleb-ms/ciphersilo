package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.crypto.CipherSiloCryptoEngine
import com.calebms.ciphersilo.core.database.EncryptedPreferenceStore
import com.calebms.ciphersilo.core.database.LocalKeyCipher
import com.calebms.ciphersilo.core.model.AddressingStyle
import com.calebms.ciphersilo.core.model.BucketConfig
import com.calebms.ciphersilo.core.model.ByteRange
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CompletedPart
import com.calebms.ciphersilo.core.model.ConnectionProbeResult
import com.calebms.ciphersilo.core.model.ObjectListPage
import com.calebms.ciphersilo.core.model.ObjectMetadata
import com.calebms.ciphersilo.core.model.ProviderPreset
import com.calebms.ciphersilo.core.model.StorageCredentials
import com.calebms.ciphersilo.core.model.StorageProvider
import com.calebms.ciphersilo.core.model.SyncPreferences
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FilterInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.Executors

/**
 * Regression test verifying that [VaultBootstrapper] never runs OkHttp / StorageProvider calls
 * or InputStream reads on the caller's thread (preventing `NetworkOnMainThreadException`).
 */
class VaultBootstrapperMainThreadTest {

    private val passThroughCipher = object : LocalKeyCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray = plaintext.copyOf()
        override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext.copyOf()
    }

    private fun testConfig() = BucketConfig(
        preset = ProviderPreset.CLOUDFLARE_R2,
        endpointUrl = "https://0123456789abcdef0123456789abcdef.r2.cloudflarestorage.com",
        bucketName = "test-r2",
        region = "auto",
        addressingStyle = AddressingStyle.PATH_STYLE,
        credentials = StorageCredentials("ak", "sk")
    )

    private class MainThreadAssertingStorage(
        private val delegate: StorageProvider,
        private val forbiddenThreadName: String
    ) : StorageProvider {

        private fun checkNotMain(op: String) {
            val current = Thread.currentThread().name
            check(current != forbiddenThreadName) {
                "Network/stream operation '$op' executed on forbidden thread '$current'"
            }
        }

        private fun wrapStream(op: String, input: InputStream): InputStream =
            object : FilterInputStream(input) {
                override fun read(): Int {
                    checkNotMain("$op.read()")
                    return super.read()
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    checkNotMain("$op.read(buf)")
                    return super.read(b, off, len)
                }
            }

        override suspend fun probeBucket(): CipherSiloResult<ConnectionProbeResult> {
            checkNotMain("probeBucket")
            return delegate.probeBucket()
        }

        override suspend fun headObject(key: String): CipherSiloResult<ObjectMetadata?> {
            checkNotMain("headObject($key)")
            return delegate.headObject(key)
        }

        override suspend fun getObject(key: String): CipherSiloResult<InputStream> {
            checkNotMain("getObject($key)")
            return when (val res = delegate.getObject(key)) {
                is CipherSiloResult.Success -> CipherSiloResult.Success(wrapStream("getObject($key)", res.value))
                is CipherSiloResult.Failure -> res
            }
        }

        override suspend fun getObjectRange(key: String, range: ByteRange): CipherSiloResult<InputStream> {
            checkNotMain("getObjectRange($key)")
            return when (val res = delegate.getObjectRange(key, range)) {
                is CipherSiloResult.Success -> CipherSiloResult.Success(wrapStream("getObjectRange($key)", res.value))
                is CipherSiloResult.Failure -> res
            }
        }

        override suspend fun putObject(
            key: String,
            contentLength: Long,
            contentType: String,
            bodyProvider: () -> InputStream
        ): CipherSiloResult<ObjectMetadata> {
            checkNotMain("putObject($key)")
            return delegate.putObject(key, contentLength, contentType, bodyProvider)
        }

        override suspend fun deleteObject(key: String): CipherSiloResult<Unit> {
            checkNotMain("deleteObject($key)")
            return delegate.deleteObject(key)
        }

        override suspend fun deleteObjects(keys: List<String>): CipherSiloResult<List<String>> {
            checkNotMain("deleteObjects")
            return delegate.deleteObjects(keys)
        }

        override suspend fun listObjects(
            prefix: String,
            maxKeys: Int,
            continuationToken: String?
        ): CipherSiloResult<ObjectListPage> {
            checkNotMain("listObjects($prefix)")
            return delegate.listObjects(prefix, maxKeys, continuationToken)
        }

        override suspend fun initiateMultipartUpload(key: String, contentType: String): CipherSiloResult<String> {
            checkNotMain("initiateMultipartUpload")
            return delegate.initiateMultipartUpload(key, contentType)
        }

        override suspend fun uploadPart(
            key: String,
            uploadId: String,
            partNumber: Int,
            contentLength: Long,
            bodyProvider: () -> InputStream
        ): CipherSiloResult<CompletedPart> {
            checkNotMain("uploadPart")
            return delegate.uploadPart(key, uploadId, partNumber, contentLength, bodyProvider)
        }

        override suspend fun completeMultipartUpload(
            key: String,
            uploadId: String,
            parts: List<CompletedPart>
        ): CipherSiloResult<ObjectMetadata> {
            checkNotMain("completeMultipartUpload")
            return delegate.completeMultipartUpload(key, uploadId, parts)
        }

        override suspend fun abortMultipartUpload(key: String, uploadId: String): CipherSiloResult<Unit> {
            checkNotMain("abortMultipartUpload")
            return delegate.abortMultipartUpload(key, uploadId)
        }
    }

    @Test
    fun probeAndUnlockNeverRunNetworkOrStreamReadsOnCallerThread() {
        val tempDir = Files.createTempDirectory("cs-mainthread-").toFile()
        val mainExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "fake-main-thread").apply { isDaemon = true }
        }
        val fakeMainDispatcher = mainExecutor.asCoroutineDispatcher()
        try {
            val rawStorage = InMemoryStorageProvider()
            val guardedStorage = MainThreadAssertingStorage(rawStorage, "fake-main-thread")
            val crypto = CipherSiloCryptoEngine(TestSodiumPrimitives())
            val localStore = InMemoryVaultLocalStore()
            val secretStore = EncryptedPreferenceStore(File(tempDir, "secrets.enc"), passThroughCipher)
            val bootstrapper = VaultBootstrapper(guardedStorage, crypto, localStore, secretStore)

            val config = testConfig()
            val pass = "strong-passphrase-2026".toCharArray()

            runBlocking(fakeMainDispatcher) {
                val init = bootstrapper.initializeNewVault(
                    config = config,
                    passphrase = pass.copyOf(),
                    deviceFriendlyName = "Phone",
                    initialBackupRules = emptyList(),
                    syncPreferences = SyncPreferences()
                )
                assertTrue("Expected init success, got $init", init is CipherSiloResult.Success)
                val mnemonic = (init as CipherSiloResult.Success).value.recoveryMnemonicWords

                val probe = bootstrapper.probeBucket()
                assertTrue("Expected probe success, got $probe", probe is CipherSiloResult.Success)

                val unlockPass = bootstrapper.unlockWithPassphrase(
                    config = config,
                    passphrase = pass.copyOf(),
                    deviceFriendlyName = "Phone",
                    rebuildLocalIndex = false
                )
                assertTrue("Expected passphrase unlock success, got $unlockPass", unlockPass is CipherSiloResult.Success)

                val unlockRecovery = bootstrapper.unlockWithRecoveryKey(
                    config = config,
                    mnemonicWords = mnemonic,
                    deviceFriendlyName = "Phone",
                    rebuildLocalIndex = false
                )
                assertTrue("Expected recovery unlock success, got $unlockRecovery", unlockRecovery is CipherSiloResult.Success)
            }
        } finally {
            fakeMainDispatcher.close()
            mainExecutor.shutdownNow()
            tempDir.deleteRecursively()
        }
    }
}
