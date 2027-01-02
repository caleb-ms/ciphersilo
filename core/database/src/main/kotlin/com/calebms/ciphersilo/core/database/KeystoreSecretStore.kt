package com.calebms.ciphersilo.core.database

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import com.calebms.ciphersilo.core.model.AddressingStyle
import com.calebms.ciphersilo.core.model.BucketConfig
import com.calebms.ciphersilo.core.model.MasterKey
import com.calebms.ciphersilo.core.model.NetworkConstraint
import com.calebms.ciphersilo.core.model.ProviderPreset
import com.calebms.ciphersilo.core.model.SensitiveBytes
import com.calebms.ciphersilo.core.model.SftpAuthMode
import com.calebms.ciphersilo.core.model.StorageCredentials
import com.calebms.ciphersilo.core.model.SyncPreferences
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface LocalKeyCipher {
    fun encrypt(plaintext: ByteArray): ByteArray
    fun decrypt(ciphertext: ByteArray): ByteArray
}

/**
 * Hardware-backed Android Keystore AES-256-GCM cipher (StrongBox preferred, TEE fallback).
 * Output wire format: `12-byte IV || ciphertext + 16-byte GCM tag`.
 */
class AndroidKeystoreAesGcmCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : LocalKeyCipher {

    override fun encrypt(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plaintext)
        return ByteArray(iv.size + encrypted.size).also { out ->
            System.arraycopy(iv, 0, out, 0, iv.size)
            System.arraycopy(encrypted, 0, out, iv.size, encrypted.size)
        }
    }

    override fun decrypt(ciphertext: ByteArray): ByteArray {
        require(ciphertext.size > GCM_IV_BYTES) { "Encrypted payload is truncated" }
        val iv = ciphertext.copyOfRange(0, GCM_IV_BYTES)
        val body = ciphertext.copyOfRange(GCM_IV_BYTES, ciphertext.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(body)
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(keyAlias, null) as? SecretKey)?.let { return it }

        return try {
            generateKey(useStrongBox = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
        } catch (_: StrongBoxUnavailableException) {
            generateKey(useStrongBox = false)
        }
    }

    private fun generateKey(useStrongBox: Boolean): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && useStrongBox) {
                    setIsStrongBoxBacked(true)
                }
            }
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "ciphersilo_local_secrets_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
    }
}

@Serializable
private data class StoredSecretsDto(
    val deviceId: String? = null,
    val bucketConfig: StoredBucketConfigDto? = null,
    val cachedMasterKeyBase64: String? = null,
    val syncPreferences: StoredSyncPreferencesDto = StoredSyncPreferencesDto()
)

@Serializable
private data class StoredBucketConfigDto(
    val preset: String,
    val endpointUrl: String,
    val bucketName: String,
    val region: String,
    val addressingStyle: String,
    val accessKeyId: String,
    val secretAccessKey: String,
    val sessionToken: String? = null,
    val sftpAuthMode: String? = null,
    val sftpPrivateKeyPem: String? = null,
    val sftpPrivateKeyPassphrase: String? = null,
    val sftpPinnedHostKeyFingerprint: String? = null
)

@Serializable
private data class StoredSyncPreferencesDto(
    val networkConstraint: String = NetworkConstraint.WIFI_ONLY.name,
    val requireCharging: Boolean = false,
    val periodicIntervalMinutes: Long? = 360L,
    val biometricLockEnabled: Boolean = false
)

/**
 * Atomic, encrypted local store for S3 credentials, cached Master Key, device ID, and sync prefs.
 * Never persists plaintext credentials on disk and never logs secret values.
 */
class EncryptedPreferenceStore(
    private val storageFile: File,
    private val cipher: LocalKeyCipher
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    fun getOrCreateDeviceId(): String = synchronized(lock) {
        val current = readStateLocked()
        if (!current.deviceId.isNullOrBlank()) {
            return current.deviceId
        }
        val newId = UUID.randomUUID().toString()
        writeStateLocked(current.copy(deviceId = newId))
        newId
    }

    fun saveBucketConfig(config: BucketConfig) = synchronized(lock) {
        val current = readStateLocked()
        writeStateLocked(
            current.copy(
                bucketConfig = StoredBucketConfigDto(
                    preset = config.preset.name,
                    endpointUrl = config.endpointUrl,
                    bucketName = config.bucketName,
                    region = config.region,
                    addressingStyle = config.addressingStyle.name,
                    accessKeyId = config.credentials.accessKeyId,
                    secretAccessKey = config.credentials.secretAccessKey,
                    sessionToken = config.credentials.sessionToken,
                    sftpAuthMode = config.credentials.sftpAuthMode.name,
                    sftpPrivateKeyPem = config.credentials.sftpPrivateKeyPem,
                    sftpPrivateKeyPassphrase = config.credentials.sftpPrivateKeyPassphrase,
                    sftpPinnedHostKeyFingerprint = config.credentials.sftpPinnedHostKeyFingerprint
                )
            )
        )
    }

    fun loadBucketConfig(): BucketConfig? = synchronized(lock) {
        val dto = readStateLocked().bucketConfig ?: return null
        BucketConfig(
            preset = ProviderPreset.valueOf(dto.preset),
            endpointUrl = dto.endpointUrl,
            bucketName = dto.bucketName,
            region = dto.region,
            addressingStyle = AddressingStyle.valueOf(dto.addressingStyle),
            credentials = StorageCredentials(
                accessKeyId = dto.accessKeyId,
                secretAccessKey = dto.secretAccessKey,
                sessionToken = dto.sessionToken,
                sftpAuthMode = dto.sftpAuthMode
                    ?.let { raw -> runCatching { SftpAuthMode.valueOf(raw) }.getOrNull() }
                    ?: SftpAuthMode.PASSWORD,
                sftpPrivateKeyPem = dto.sftpPrivateKeyPem,
                sftpPrivateKeyPassphrase = dto.sftpPrivateKeyPassphrase,
                sftpPinnedHostKeyFingerprint = dto.sftpPinnedHostKeyFingerprint
            )
        )
    }

    fun saveCachedMasterKey(masterKey: MasterKey) = synchronized(lock) {
        val raw = masterKey.secret.copyBytes()
        try {
            val encoded = Base64.getEncoder().encodeToString(raw)
            val current = readStateLocked()
            writeStateLocked(current.copy(cachedMasterKeyBase64 = encoded))
        } finally {
            raw.fill(0)
        }
    }

    fun loadCachedMasterKey(): MasterKey? = synchronized(lock) {
        val encoded = readStateLocked().cachedMasterKeyBase64 ?: return null
        val raw = Base64.getDecoder().decode(encoded)
        MasterKey(SensitiveBytes(raw))
    }

    fun clearCachedMasterKey() = synchronized(lock) {
        val current = readStateLocked()
        if (current.cachedMasterKeyBase64 != null) {
            writeStateLocked(current.copy(cachedMasterKeyBase64 = null))
        }
    }

    fun saveSyncPreferences(prefs: SyncPreferences) = synchronized(lock) {
        val current = readStateLocked()
        writeStateLocked(
            current.copy(
                syncPreferences = StoredSyncPreferencesDto(
                    networkConstraint = prefs.networkConstraint.name,
                    requireCharging = prefs.requireCharging,
                    periodicIntervalMinutes = prefs.periodicIntervalMinutes,
                    biometricLockEnabled = prefs.biometricLockEnabled
                )
            )
        )
    }

    fun loadSyncPreferences(): SyncPreferences = synchronized(lock) {
        val dto = readStateLocked().syncPreferences
        SyncPreferences(
            networkConstraint = NetworkConstraint.valueOf(dto.networkConstraint),
            requireCharging = dto.requireCharging,
            periodicIntervalMinutes = dto.periodicIntervalMinutes,
            biometricLockEnabled = dto.biometricLockEnabled
        )
    }

    fun clearAll() = synchronized(lock) {
        if (storageFile.exists()) {
            storageFile.delete()
        }
    }

    private fun readStateLocked(): StoredSecretsDto {
        if (!storageFile.exists()) return StoredSecretsDto()
        val encrypted = storageFile.readBytes()
        val decrypted = cipher.decrypt(encrypted)
        return try {
            json.decodeFromString<StoredSecretsDto>(String(decrypted, StandardCharsets.UTF_8))
        } finally {
            decrypted.fill(0)
        }
    }

    private fun writeStateLocked(state: StoredSecretsDto) {
        storageFile.parentFile?.mkdirs()
        val plain = json.encodeToString(state).toByteArray(StandardCharsets.UTF_8)
        val encrypted = try {
            cipher.encrypt(plain)
        } finally {
            plain.fill(0)
        }
        val tmpFile = File(storageFile.parentFile, "${storageFile.name}.tmp")
        tmpFile.writeBytes(encrypted)
        if (!tmpFile.renameTo(storageFile)) {
            storageFile.writeBytes(encrypted)
            tmpFile.delete()
        }
    }
}
