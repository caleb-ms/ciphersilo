package com.calebms.ciphersilo.core.database

import com.calebms.ciphersilo.core.model.AddressingStyle
import com.calebms.ciphersilo.core.model.BucketConfig
import com.calebms.ciphersilo.core.model.MasterKey
import com.calebms.ciphersilo.core.model.NetworkConstraint
import com.calebms.ciphersilo.core.model.ProviderPreset
import com.calebms.ciphersilo.core.model.SensitiveBytes
import com.calebms.ciphersilo.core.model.SftpAuthMode
import com.calebms.ciphersilo.core.model.StorageCredentials
import com.calebms.ciphersilo.core.model.SyncPreferences
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class KeystoreSecretStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class SoftwareAesGcmCipher : LocalKeyCipher {
        private val key = SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")
        private val rng = SecureRandom()

        override fun encrypt(plaintext: ByteArray): ByteArray {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            val body = cipher.doFinal(plaintext)
            return iv + body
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
    fun encryptedStoreRoundTripsAndKeepsZeroPlaintextOnDisk() {
        val file = File(tempFolder.root, "secrets.enc")
        val store = EncryptedPreferenceStore(file, SoftwareAesGcmCipher())

        val deviceId = store.getOrCreateDeviceId()
        assertEquals(deviceId, store.getOrCreateDeviceId())

        val config = BucketConfig(
            preset = ProviderPreset.CLOUDFLARE_R2,
            endpointUrl = "https://acct.r2.cloudflarestorage.com",
            bucketName = "my-secret-bucket",
            region = "auto",
            addressingStyle = AddressingStyle.PATH_STYLE,
            credentials = StorageCredentials(
                accessKeyId = "AKIA_SUPER_SECRET_KEY_ID",
                secretAccessKey = "ULTRA_SECRET_ACCESS_TOKEN_XYZ"
            )
        )
        store.saveBucketConfig(config)

        val mkBytes = ByteArray(32) { (0xA0 + it).toByte() }
        MasterKey(SensitiveBytes(mkBytes.copyOf())).use { store.saveCachedMasterKey(it) }

        val prefs = SyncPreferences(
            networkConstraint = NetworkConstraint.WIFI_AND_MOBILE,
            requireCharging = true,
            periodicIntervalMinutes = 720L,
            biometricLockEnabled = true
        )
        store.saveSyncPreferences(prefs)

        // Verify disk file contains ZERO plaintext secrets.
        val rawText = file.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(rawText.contains("AKIA_SUPER_SECRET_KEY_ID"))
        assertFalse(rawText.contains("ULTRA_SECRET_ACCESS_TOKEN_XYZ"))
        assertFalse(rawText.contains("my-secret-bucket"))

        // Reload and verify values round-trip identically.
        assertEquals(config, store.loadBucketConfig())
        assertEquals(prefs, store.loadSyncPreferences())
        val loadedMk = store.loadCachedMasterKey()
        assertNotNull(loadedMk)
        loadedMk!!.use { assertArrayEquals(mkBytes, it.secret.copyBytes()) }

        // Lock clears cached MK while keeping bucket config and device ID intact.
        store.clearCachedMasterKey()
        assertNull(store.loadCachedMasterKey())
        assertEquals(config, store.loadBucketConfig())
        assertEquals(deviceId, store.getOrCreateDeviceId())
    }

    @Test(expected = Exception::class)
    fun tamperedCiphertextFailsDecryption() {
        val file = File(tempFolder.root, "secrets_tamper.enc")
        val store = EncryptedPreferenceStore(file, SoftwareAesGcmCipher())
        store.getOrCreateDeviceId()

        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0x01).toByte()
        file.writeBytes(bytes)

        store.loadBucketConfig()
    }

    @Test
    fun sftpPrivateKeyPassphraseAndPinnedHostKeyRoundTripAndWipeOnClearAll() {
        val file = File(tempFolder.root, "secrets_sftp.enc")
        val store = EncryptedPreferenceStore(file, SoftwareAesGcmCipher())
        val fakePem = "-----BEGIN OPENSSH PRIVATE KEY-----\nTESTKEYMATERIAL\n-----END OPENSSH PRIVATE KEY-----"
        val config = BucketConfig(
            preset = ProviderPreset.SFTP,
            endpointUrl = "sftp://nas.example.com:2222",
            bucketName = "/CipherSilo",
            region = "sftp",
            addressingStyle = AddressingStyle.PATH_STYLE,
            credentials = StorageCredentials(
                accessKeyId = "nasuser",
                secretAccessKey = "",
                sftpAuthMode = SftpAuthMode.PRIVATE_KEY,
                sftpPrivateKeyPem = fakePem,
                sftpPrivateKeyPassphrase = "secret-key-passphrase",
                sftpPinnedHostKeyFingerprint = "SHA256:pinnedFingerprintValue"
            )
        )
        store.saveBucketConfig(config)

        val rawText = file.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(rawText.contains("TESTKEYMATERIAL"))
        assertFalse(rawText.contains("secret-key-passphrase"))
        assertFalse(rawText.contains("pinnedFingerprintValue"))

        assertEquals(config, store.loadBucketConfig())

        store.clearAll()
        assertNull(store.loadBucketConfig())
    }
}
