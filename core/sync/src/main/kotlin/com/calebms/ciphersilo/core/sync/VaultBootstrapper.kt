package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.database.EncryptedPreferenceStore
import com.calebms.ciphersilo.core.database.VaultLocalStore
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BucketConfig
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.ConnectionProbeResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.CryptoEngine
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.MasterKey
import com.calebms.ciphersilo.core.model.StorageProvider
import com.calebms.ciphersilo.core.model.SyncPreferences
import com.calebms.ciphersilo.core.model.VaultEnvelopeSummary
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

data class VaultInitOutcome(
    val summary: VaultEnvelopeSummary,
    val masterKey: MasterKey,
    val recoveryMnemonicWords: List<String>,
    val mainRootFolder: VaultFolder
)

data class VaultUnlockOutcome(
    val summary: VaultEnvelopeSummary,
    val masterKey: MasterKey,
    val pullSummary: PullSummary
)

/**
 * Orchestrates vault detection (`HEAD vault.json`), safe initialization (refusing to overwrite
 * an existing vault), unlocking via passphrase or 24-word BIP39 recovery key, full bucket
 * hydration, and device profile publishing.
 *
 * Security invariant: never logs passphrases, BIP39 words, API keys, or unwrapped keys.
 */
class VaultBootstrapper(
    private val storage: StorageProvider,
    private val crypto: CryptoEngine,
    private val localStore: VaultLocalStore,
    private val secretStore: EncryptedPreferenceStore,
    private val appVersion: String = "0.1.0",
    private val clockEpochMs: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
) {

    suspend fun probeBucket(): CipherSiloResult<ConnectionProbeResult> = withContext(ioDispatcher) {
        val probe = when (val result = storage.probeBucket()) {
            is CipherSiloResult.Success -> result.value
            is CipherSiloResult.Failure -> return@withContext result
        }
        if (!probe.existingVaultDetected) {
            return@withContext CipherSiloResult.Success(probe)
        }
        val vaultJson = when (val fetched = downloadVaultJson()) {
            is CipherSiloResult.Success -> fetched.value
            is CipherSiloResult.Failure -> return@withContext fetched
        }
        val summary = when (val parsed = crypto.parseVaultSummary(vaultJson)) {
            is CipherSiloResult.Success -> parsed.value
            is CipherSiloResult.Failure -> return@withContext parsed
        }
        CipherSiloResult.Success(probe.copy(vaultEnvelopeSummary = summary))
    }

    suspend fun initializeNewVault(
        config: BucketConfig,
        passphrase: CharArray,
        deviceFriendlyName: String,
        initialBackupRules: List<BackupRule>,
        syncPreferences: SyncPreferences
    ): CipherSiloResult<VaultInitOutcome> = withContext(ioDispatcher) {
        // Hard safety guard: never overwrite an existing vault.json.
        when (val existingHead = storage.headObject(CryptoConstants.VAULT_METADATA_KEY)) {
            is CipherSiloResult.Failure -> return@withContext existingHead
            is CipherSiloResult.Success -> if (existingHead.value != null) {
                return@withContext CipherSiloResult.Failure(CipherSiloError.VaultError.AlreadyExists)
            }
        }

        val now = clockEpochMs()
        val vaultId = UUID.randomUUID().toString()
        val init = when (
            val created = withContext(defaultDispatcher) {
                crypto.createVaultEnvelope(vaultId, passphrase, now)
            }
        ) {
            is CipherSiloResult.Success -> created.value
            is CipherSiloResult.Failure -> return@withContext created
        }

        val vaultBytes = init.vaultJsonUtf8.toByteArray(StandardCharsets.UTF_8)
        when (val put = storage.putObject(
            key = CryptoConstants.VAULT_METADATA_KEY,
            contentLength = vaultBytes.size.toLong(),
            contentType = "application/json"
        ) { ByteArrayInputStream(vaultBytes) }) {
            is CipherSiloResult.Success -> Unit
            is CipherSiloResult.Failure -> {
                init.masterKey.close()
                return@withContext put
            }
        }

        val deviceId = secretStore.getOrCreateDeviceId()
        val syncEngine = JournalSyncEngine(
            storage = storage,
            crypto = crypto,
            localStore = localStore,
            localDeviceId = deviceId,
            clockEpochMs = clockEpochMs,
            ioDispatcher = ioDispatcher
        )
        val mainRoot = VaultFolder(
            folderId = MAIN_ROOT_FOLDER_ID,
            parentId = null,
            name = "Main",
            isMainRoot = true,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
            isDeleted = false,
            modifiedByDeviceId = deviceId
        )
        syncEngine.recordLocalFolderMutation(mainRoot)

        when (val flushed = syncEngine.flushPendingJournal(init.masterKey)) {
            is CipherSiloResult.Success -> Unit
            is CipherSiloResult.Failure -> {
                init.masterKey.close()
                return@withContext flushed
            }
        }

        val profile = DeviceProfile(
            deviceId = deviceId,
            friendlyName = deviceFriendlyName,
            appVersion = appVersion,
            lastSyncEpochMs = now,
            platform = "Android",
            firstConnectedAtEpochMs = now
        )
        when (val pub = syncEngine.publishDeviceProfile(init.masterKey, profile)) {
            is CipherSiloResult.Success -> Unit
            is CipherSiloResult.Failure -> {
                init.masterKey.close()
                return@withContext pub
            }
        }

        for (rule in initialBackupRules) {
            localStore.upsertBackupRule(rule)
        }
        secretStore.saveBucketConfig(config)
        secretStore.saveSyncPreferences(syncPreferences)
        secretStore.saveCachedMasterKey(init.masterKey)

        CipherSiloResult.Success(
            VaultInitOutcome(
                summary = init.summary,
                masterKey = init.masterKey,
                recoveryMnemonicWords = init.recoveryMnemonicWords,
                mainRootFolder = mainRoot
            )
        )
    }

    suspend fun unlockWithPassphrase(
        config: BucketConfig,
        passphrase: CharArray,
        deviceFriendlyName: String,
        rebuildLocalIndex: Boolean = true
    ): CipherSiloResult<VaultUnlockOutcome> = unlockInternal(
        config = config,
        deviceFriendlyName = deviceFriendlyName,
        rebuildLocalIndex = rebuildLocalIndex
    ) { vaultJson -> crypto.unlockWithPassphrase(vaultJson, passphrase) }

    suspend fun unlockWithRecoveryKey(
        config: BucketConfig,
        mnemonicWords: List<String>,
        deviceFriendlyName: String,
        rebuildLocalIndex: Boolean = true
    ): CipherSiloResult<VaultUnlockOutcome> = unlockInternal(
        config = config,
        deviceFriendlyName = deviceFriendlyName,
        rebuildLocalIndex = rebuildLocalIndex
    ) { vaultJson -> crypto.unlockWithRecoveryKey(vaultJson, mnemonicWords) }

    private suspend fun unlockInternal(
        config: BucketConfig,
        deviceFriendlyName: String,
        rebuildLocalIndex: Boolean,
        unwrap: (String) -> CipherSiloResult<MasterKey>
    ): CipherSiloResult<VaultUnlockOutcome> = withContext(ioDispatcher) {
        val vaultJson = when (val fetched = downloadVaultJson()) {
            is CipherSiloResult.Success -> fetched.value
            is CipherSiloResult.Failure -> return@withContext fetched
        }
        val summary = when (val parsed = crypto.parseVaultSummary(vaultJson)) {
            is CipherSiloResult.Success -> parsed.value
            is CipherSiloResult.Failure -> return@withContext parsed
        }
        val masterKey = when (
            val unwrapped = withContext(defaultDispatcher) {
                unwrap(vaultJson)
            }
        ) {
            is CipherSiloResult.Success -> unwrapped.value
            is CipherSiloResult.Failure -> return@withContext unwrapped
        }

        val deviceId = secretStore.getOrCreateDeviceId()
        val syncEngine = JournalSyncEngine(
            storage = storage,
            crypto = crypto,
            localStore = localStore,
            localDeviceId = deviceId,
            clockEpochMs = clockEpochMs,
            ioDispatcher = ioDispatcher
        )
        val pullSummary = when (
            val pulled = if (rebuildLocalIndex) {
                syncEngine.rebuildLocalIndexFromBucket(masterKey)
            } else {
                // Non-destructive merge: preserves all locally indexed files, folders & pending journal ops.
                syncEngine.pullRemoteChanges(masterKey)
            }
        ) {
            is CipherSiloResult.Success -> pulled.value
            is CipherSiloResult.Failure -> {
                masterKey.close()
                return@withContext pulled
            }
        }

        if (localStore.getMainRootFolder() == null) {
            val now = clockEpochMs()
            localStore.upsertFolder(
                VaultFolder(
                    folderId = MAIN_ROOT_FOLDER_ID,
                    parentId = null,
                    name = "Main",
                    isMainRoot = true,
                    createdAtEpochMs = now,
                    updatedAtEpochMs = now,
                    isDeleted = false,
                    modifiedByDeviceId = deviceId
                )
            )
        }

        // Pull all connected device profiles before publishing ours so prior firstConnectedAt is preserved.
        runCatching { syncEngine.pullDeviceProfiles(masterKey) }

        val profile = DeviceProfile(
            deviceId = deviceId,
            friendlyName = deviceFriendlyName,
            appVersion = appVersion,
            lastSyncEpochMs = clockEpochMs(),
            platform = "Android"
        )
        when (val pub = syncEngine.publishDeviceProfile(masterKey, profile)) {
            is CipherSiloResult.Success -> Unit
            is CipherSiloResult.Failure -> {
                masterKey.close()
                return@withContext pub
            }
        }

        secretStore.saveBucketConfig(config)
        secretStore.saveCachedMasterKey(masterKey)

        CipherSiloResult.Success(
            VaultUnlockOutcome(
                summary = summary,
                masterKey = masterKey,
                pullSummary = pullSummary
            )
        )
    }

    private suspend fun downloadVaultJson(): CipherSiloResult<String> = withContext(ioDispatcher) {
        when (val head = storage.headObject(CryptoConstants.VAULT_METADATA_KEY)) {
            is CipherSiloResult.Failure -> head
            is CipherSiloResult.Success -> if (head.value == null) {
                CipherSiloResult.Failure(CipherSiloError.VaultError.NotFound)
            } else {
                when (val get = storage.getObject(CryptoConstants.VAULT_METADATA_KEY)) {
                    is CipherSiloResult.Success -> CipherSiloResult.Success(
                        get.value.use { it.readBytes().toString(StandardCharsets.UTF_8) }
                    )
                    is CipherSiloResult.Failure -> get
                }
            }
        }
    }

    companion object {
        const val MAIN_ROOT_FOLDER_ID = "main-root"
    }
}
