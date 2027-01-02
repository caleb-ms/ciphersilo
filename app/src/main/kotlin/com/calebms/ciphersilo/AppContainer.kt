package com.calebms.ciphersilo

import android.content.Context
import android.os.Build
import android.os.StatFs
import androidx.work.WorkManager
import com.calebms.ciphersilo.core.crypto.CipherSiloCryptoEngine
import com.calebms.ciphersilo.core.database.AndroidKeystoreAesGcmCipher
import com.calebms.ciphersilo.core.database.CipherSiloDatabase
import com.calebms.ciphersilo.core.database.EncryptedPreferenceStore
import com.calebms.ciphersilo.core.database.RoomVaultLocalStore
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BucketConfig
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CloudThumbnailSource
import com.calebms.ciphersilo.core.model.ConnectionProbeResult
import com.calebms.ciphersilo.core.model.MasterKey
import com.calebms.ciphersilo.core.model.MediaPreviewSource
import com.calebms.ciphersilo.core.model.PassphraseStrength
import com.calebms.ciphersilo.core.model.ProviderPreset
import com.calebms.ciphersilo.core.model.StorageProvider
import com.calebms.ciphersilo.core.model.SyncPreferences
import com.calebms.ciphersilo.core.model.ThemeMode
import com.calebms.ciphersilo.core.model.UsageSummary
import com.calebms.ciphersilo.core.storage.GoogleDriveOAuthHelper
import com.calebms.ciphersilo.core.storage.GoogleDriveStorageProvider
import com.calebms.ciphersilo.core.storage.LoopbackOAuthCallbackServer
import com.calebms.ciphersilo.core.storage.OkHttpGoogleDriveTokenClient
import com.calebms.ciphersilo.core.storage.OkHttpS3StorageProvider
import com.calebms.ciphersilo.core.storage.WebDavStorageProvider
import com.calebms.ciphersilo.core.sync.AndroidMediaStoreFileExporter
import com.calebms.ciphersilo.core.sync.AndroidMediaStoreScanner
import com.calebms.ciphersilo.core.sync.AndroidSafDownloadFolderBridge
import com.calebms.ciphersilo.core.sync.AndroidSyncConstraintChecker
import com.calebms.ciphersilo.core.sync.AndroidThumbnailGenerator
import com.calebms.ciphersilo.core.sync.AutoBackupWorker
import com.calebms.ciphersilo.core.sync.BackupPipelineEngine
import com.calebms.ciphersilo.core.sync.BackupWorkScheduler
import com.calebms.ciphersilo.core.sync.BackupWorkerRegistry
import com.calebms.ciphersilo.core.sync.CipherSiloNotificationHelper
import com.calebms.ciphersilo.core.sync.CustomFolderFileExporter
import com.calebms.ciphersilo.core.sync.DefaultVaultRepository
import com.calebms.ciphersilo.core.sync.DownloadPipelineEngine
import com.calebms.ciphersilo.core.sync.DownloadWorkerRegistry
import com.calebms.ciphersilo.core.sync.EncryptedCloudThumbnailManager
import com.calebms.ciphersilo.core.sync.LocalReconciliationEngine
import com.calebms.ciphersilo.core.sync.PreviewMediaCacheManager
import com.calebms.ciphersilo.core.sync.VaultBootstrapper
import com.calebms.ciphersilo.feature.onboarding.GoogleDriveAuthBridge
import com.calebms.ciphersilo.feature.onboarding.GoogleDriveAuthResult
import com.calebms.ciphersilo.feature.onboarding.OnboardingGateway
import com.calebms.ciphersilo.feature.rules.SettingsGateway
import com.calebms.ciphersilo.feature.rules.SyncPreferencesGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

sealed interface SessionState {
    data object NeedsOnboarding : SessionState

    data class Locked(
        val bucketConfig: BucketConfig,
        val canUnlockWithBiometric: Boolean = false
    ) : SessionState

    data class Unlocked(
        val bucketConfig: BucketConfig,
        val localDeviceId: String,
        val repository: DefaultVaultRepository,
        val previewSource: MediaPreviewSource,
        val cloudThumbnailSource: CloudThumbnailSource,
        val prefsGateway: SyncPreferencesGateway,
        val settingsGateway: SettingsGateway
    ) : SessionState
}

/**
 * Production dependency container for `:app`.
 *
 * Security invariants:
 * - Zero logging of passphrases, BIP39 recovery words, API keys, or decrypted filenames.
 * - Never keeps `MasterKey` cached when biometric lock is enabled or after manual lock.
 * - `OnboardingFlow` remains mounted after vault creation/unlock until `completeOnboarding(...)`
 *   so the user always completes the 24-word BIP39 display & verification steps.
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val database = CipherSiloDatabase.create(appContext)
    val localStore = RoomVaultLocalStore(database)
    val secretStore = EncryptedPreferenceStore(
        storageFile = File(appContext.filesDir, "ciphersilo_secrets.enc"),
        cipher = AndroidKeystoreAesGcmCipher()
    )
    private val crypto = CipherSiloCryptoEngine.android()
    private val mediaScanner = AndroidMediaStoreScanner(appContext)
    private val defaultFileExporter = AndroidMediaStoreFileExporter(appContext)
    private val safDownloadBridge = AndroidSafDownloadFolderBridge(appContext)
    private val fileExporter = CustomFolderFileExporter(
        defaultExporter = defaultFileExporter,
        customDownloadTreeUriProvider = { _customDownloadTreeUri.value },
        safBridge = safDownloadBridge,
        onCustomFolderFallback = { staleUri -> handleCustomDownloadFolderFallback(staleUri) }
    )
    private val thumbnailGenerator = AndroidThumbnailGenerator(appContext)
    private val workScheduler = BackupWorkScheduler(WorkManager.getInstance(appContext))
    val previewDir: File = File(appContext.cacheDir, PreviewMediaCacheManager.PREVIEW_DIR_NAME)
    private val downloadTempDir: File = File(appContext.cacheDir, "download_tmp")
    private val thumbCacheDir: File = File(appContext.cacheDir, EncryptedCloudThumbnailManager.THUMB_CACHE_DIR_NAME)
    private val thumbCacheCipher = AndroidKeystoreAesGcmCipher("ciphersilo_thumb_cache_v1")

    private val _downloadEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val downloadEvents: SharedFlow<String> = _downloadEvents.asSharedFlow()

    fun clearAllMediaPreviews() {
        PreviewMediaCacheManager.clearDirectoryContents(previewDir)
    }

    private val prefsFlow = MutableStateFlow(secretStore.loadSyncPreferences())

    @Volatile
    private var activeMasterKey: MasterKey? = null

    @Volatile
    private var pendingConfig: BucketConfig? = null

    @Volatile
    private var pendingMasterKey: MasterKey? = null

    private val _sessionState = MutableStateFlow<SessionState>(determineInitialSessionState())
    val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

    val onboardingGateway: OnboardingGateway = object : OnboardingGateway {
        override fun evaluatePassphraseStrength(passphrase: CharArray): PassphraseStrength =
            crypto.evaluatePassphraseStrength(passphrase)

        override fun validateRecoveryMnemonic(words: List<String>): Boolean =
            crypto.validateRecoveryMnemonic(words)

        override suspend fun probeBucket(config: BucketConfig): CipherSiloResult<ConnectionProbeResult> =
            bootstrapperFor(config).probeBucket()

        override suspend fun initializeNewVault(
            config: BucketConfig,
            passphrase: CharArray,
            defaultBackupRules: List<BackupRule>,
            syncPreferences: SyncPreferences
        ): CipherSiloResult<List<String>> {
            return when (
                val res = bootstrapperFor(config).initializeNewVault(
                    config = config,
                    passphrase = passphrase,
                    deviceFriendlyName = deviceFriendlyName(),
                    initialBackupRules = defaultBackupRules,
                    syncPreferences = syncPreferences
                )
            ) {
                is CipherSiloResult.Success -> {
                    prefsFlow.value = syncPreferences
                    replacePendingSession(config, res.value.masterKey)
                    CipherSiloResult.Success(res.value.recoveryMnemonicWords)
                }
                is CipherSiloResult.Failure -> res
            }
        }

        override suspend fun unlockWithPassphrase(
            config: BucketConfig,
            passphrase: CharArray
        ): CipherSiloResult<Int> {
            return when (
                val res = bootstrapperFor(config).unlockWithPassphrase(
                    config = config,
                    passphrase = passphrase,
                    deviceFriendlyName = deviceFriendlyName()
                )
            ) {
                is CipherSiloResult.Success -> {
                    replacePendingSession(config, res.value.masterKey)
                    CipherSiloResult.Success(countActiveLocalFiles())
                }
                is CipherSiloResult.Failure -> res
            }
        }

        override suspend fun unlockWithRecoveryKey(
            config: BucketConfig,
            mnemonicWords: List<String>
        ): CipherSiloResult<Int> {
            return when (
                val res = bootstrapperFor(config).unlockWithRecoveryKey(
                    config = config,
                    mnemonicWords = mnemonicWords,
                    deviceFriendlyName = deviceFriendlyName()
                )
            ) {
                is CipherSiloResult.Success -> {
                    replacePendingSession(config, res.value.masterKey)
                    CipherSiloResult.Success(countActiveLocalFiles())
                }
                is CipherSiloResult.Failure -> res
            }
        }
    }

    fun completeOnboarding(triggerInitialSync: Boolean) {
        val config = pendingConfig ?: secretStore.loadBucketConfig()
        val mk = pendingMasterKey ?: secretStore.loadCachedMasterKey()
        pendingConfig = null
        pendingMasterKey = null
        if (config == null || mk == null) {
            _sessionState.value = SessionState.NeedsOnboarding
            return
        }
        val prefs = secretStore.loadSyncPreferences()
        prefsFlow.value = prefs
        resetReconciliationBannerDismissed()
        activateUnlockedSession(config, mk)
        workScheduler.applySchedule(prefs)
        if (triggerInitialSync) {
            workScheduler.enqueueImmediateSync(prefs)
        }
    }

    suspend fun unlockLockedVaultWithPassphrase(passphrase: CharArray): CipherSiloResult<Unit> =
        withContext(Dispatchers.IO) {
            val config = currentLockedConfig()
                ?: return@withContext CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
            when (
                val res = bootstrapperFor(config).unlockWithPassphrase(
                    config = config,
                    passphrase = passphrase,
                    deviceFriendlyName = deviceFriendlyName(),
                    rebuildLocalIndex = false
                )
            ) {
                is CipherSiloResult.Success -> {
                    val prefs = secretStore.loadSyncPreferences()
                    prefsFlow.value = prefs
                    activateUnlockedSession(config, res.value.masterKey)
                    workScheduler.applySchedule(prefs)
                    CipherSiloResult.Success(Unit)
                }
                is CipherSiloResult.Failure -> res
            }
        }

    suspend fun unlockLockedVaultWithRecoveryKey(words: List<String>): CipherSiloResult<Unit> =
        withContext(Dispatchers.IO) {
            if (!crypto.validateRecoveryMnemonic(words)) {
                return@withContext CipherSiloResult.Failure(CipherSiloError.CryptoError.InvalidMnemonic)
            }
            val config = currentLockedConfig()
                ?: return@withContext CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
            when (
                val res = bootstrapperFor(config).unlockWithRecoveryKey(
                    config = config,
                    mnemonicWords = words,
                    deviceFriendlyName = deviceFriendlyName(),
                    rebuildLocalIndex = false
                )
            ) {
                is CipherSiloResult.Success -> {
                    val prefs = secretStore.loadSyncPreferences()
                    prefsFlow.value = prefs
                    activateUnlockedSession(config, res.value.masterKey)
                    workScheduler.applySchedule(prefs)
                    CipherSiloResult.Success(Unit)
                }
                is CipherSiloResult.Failure -> res
            }
        }

    fun unlockWithBiometricVerified(): CipherSiloResult<Unit> {
        val config = currentLockedConfig()
            ?: return CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
        val cachedMk = secretStore.loadCachedMasterKey()
            ?: return CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
        val prefs = secretStore.loadSyncPreferences()
        prefsFlow.value = prefs
        activateUnlockedSession(config, cachedMk)
        workScheduler.applySchedule(prefs)
        return CipherSiloResult.Success(Unit)
    }

    fun isBiometricLockEnabled(): Boolean = prefsFlow.value.biometricLockEnabled

    fun ensureMasterKeyCachedForBiometric() {
        activeMasterKey?.let { secretStore.saveCachedMasterKey(it) }
    }

    @Volatile
    private var activeBackupPipeline: BackupPipelineEngine? = null

    fun lockForBiometricResume() {
        val unlocked = _sessionState.value as? SessionState.Unlocked ?: return
        if (!prefsFlow.value.biometricLockEnabled) return
        // Keep the UI strictly locked behind BiometricPrompt, while leaving the durable
        // BackupWorkerRegistry.runner & any scheduled/in-flight sync alive (Option A).
        DownloadWorkerRegistry.runner = null
        DownloadWorkerRegistry.onWorkerStopped = null
        DownloadWorkerRegistry.onPauseAction = null
        DownloadWorkerRegistry.onCancelAction = null
        clearAllMediaPreviews()
        activeMasterKey?.let { secretStore.saveCachedMasterKey(it) }
        activeMasterKey?.close()
        activeMasterKey = null
        activeBackupPipeline = null
        val canBio = secretStore.loadCachedMasterKey() != null
        _sessionState.value = SessionState.Locked(
            bucketConfig = unlocked.bucketConfig,
            canUnlockWithBiometric = canBio
        )
    }

    private fun determineInitialSessionState(): SessionState {
        val config = secretStore.loadBucketConfig() ?: return SessionState.NeedsOnboarding
        val prefs = secretStore.loadSyncPreferences()
        val cachedMk = secretStore.loadCachedMasterKey()
        return if (cachedMk != null && !prefs.biometricLockEnabled) {
            buildUnlockedSession(config, cachedMk).also {
                workScheduler.applySchedule(prefs)
            }
        } else {
            val canBio = cachedMk != null && prefs.biometricLockEnabled
            cachedMk?.close()
            SessionState.Locked(config, canUnlockWithBiometric = canBio)
        }
    }

    private fun activateUnlockedSession(config: BucketConfig, masterKey: MasterKey) {
        _sessionState.value = buildUnlockedSession(config, masterKey)
    }

    private fun buildUnlockedSession(config: BucketConfig, masterKey: MasterKey): SessionState.Unlocked {
        activeMasterKey?.takeIf { it !== masterKey }?.close()
        activeMasterKey = masterKey

        val deviceId = secretStore.getOrCreateDeviceId()
        val storage = storageProviderFor(config)
        val backupPipeline = BackupPipelineEngine(
            storage = storage,
            crypto = crypto,
            localStore = localStore,
            mediaSource = mediaScanner,
            localDeviceId = deviceId,
            deviceFriendlyName = deviceFriendlyName(),
            appVersion = BuildConfig.VERSION_NAME,
            constraintChecker = AndroidSyncConstraintChecker(appContext),
            thumbnailGenerator = thumbnailGenerator
        )
        activeBackupPipeline = backupPipeline
        val reconciliationEngine = LocalReconciliationEngine(
            localStore = localStore,
            mediaSource = mediaScanner,
            reconciliationSafTreeUrisProvider = { getAllReadableReconciliationSafTreeUris() }
        )
        val downloadPipeline = DownloadPipelineEngine(
            storage = storage,
            crypto = crypto,
            localStore = localStore,
            tempDir = downloadTempDir,
            exporter = fileExporter,
            masterKeyProvider = { activeMasterKey },
            onFileSaved = { displayName -> _downloadEvents.tryEmit("Saved $displayName") }
        )
        val repository = DefaultVaultRepository(
            storage = storage,
            crypto = crypto,
            localStore = localStore,
            secretStore = secretStore,
            localDeviceId = deviceId,
            backupPipeline = backupPipeline,
            masterKeyProvider = { activeMasterKey },
            thumbnailGenerator = thumbnailGenerator,
            reconciliationEngine = reconciliationEngine,
            downloadPipeline = downloadPipeline,
            onDownloadQueueChanged = { workScheduler.enqueueDownloads() },
            onPauseSyncRequested = { workScheduler.cancelImmediateSync() },
            runManualBackupCycle = { runner ->
                CipherSiloNotificationHelper.runBackupWithNotifications(appContext, runner)
            },
            manualSyncScope = appScope
        )
        val cloudThumbnailSource = EncryptedCloudThumbnailManager(
            cacheDir = thumbCacheDir,
            localCipher = thumbCacheCipher,
            storage = storage,
            crypto = crypto,
            masterKeyProvider = { activeMasterKey },
            shouldFetchRemoteThumbnail = {
                !AndroidSyncConstraintChecker.isActiveNetworkMetered(appContext) ||
                    _loadCloudThumbnailsOnMobileData.value
            }
        )
        val previewSource = PreviewMediaCacheManager(
            previewDir = previewDir,
            availableBytesProvider = {
                previewDir.mkdirs()
                StatFs(previewDir.absolutePath).availableBytes
            },
            decryptToStream = { fileId, output, onProgress, isCancelled ->
                repository.downloadAndDecryptFile(
                    fileId = fileId,
                    destination = output,
                    onBytesDecrypted = onProgress,
                    isCancelled = isCancelled
                )
            },
            streamSessionOpener = { file -> repository.openVideoStream(file) }
        )
        appScope.launch {
            repository.reconcileStaleTransfers(markAsPaused = false)
            if (downloadPipeline.reconcileStaleRunningDownloads()) {
                workScheduler.enqueueDownloads()
            }
            // Read-only rule-independent reconciliation on unlock (never uploads or writes journals).
            repository.reconcileLocalMedia()
            // Hydrate all connected device profiles from bucket on unlocked session launch.
            runCatching { repository.refreshConnectedDevices() }
        }
        BackupWorkerRegistry.onWorkerStopped = {
            repository.reconcileStaleTransfers(markAsPaused = false)
        }
        BackupWorkerRegistry.onPauseAction = {
            repository.pauseSync()
        }
        BackupWorkerRegistry.onCancelAction = {
            workScheduler.cancelImmediateSync()
            backupPipeline.cancelQueuedUploads()
        }
        DownloadWorkerRegistry.runner = { onProgress ->
            downloadPipeline.drainDownloadQueueWithReport(onProgress)
        }
        DownloadWorkerRegistry.onWorkerStopped = {
            if (downloadPipeline.reconcileStaleRunningDownloads()) {
                workScheduler.enqueueDownloads()
            }
        }
        DownloadWorkerRegistry.onPauseAction = {
            downloadPipeline.pauseAllDownloads()
        }
        DownloadWorkerRegistry.onCancelAction = {
            downloadPipeline.cancelAllDownloads()
        }
        val prefsGateway = object : SyncPreferencesGateway {
            override fun observePreferences(): Flow<SyncPreferences> = prefsFlow.asStateFlow()

            override suspend fun updatePreferences(prefs: SyncPreferences) {
                val previous = prefsFlow.value
                secretStore.saveSyncPreferences(prefs)
                prefsFlow.value = prefs
                val scheduleChanged =
                    previous.periodicIntervalMinutes != prefs.periodicIntervalMinutes ||
                        previous.networkConstraint != prefs.networkConstraint ||
                        previous.requireCharging != prefs.requireCharging
                workScheduler.applySchedule(prefs, replaceExisting = scheduleChanged)
            }
        }

        val settingsGateway = object : SettingsGateway {
            override fun bucketSummary(): String = when (config.preset) {
                ProviderPreset.GOOGLE_DRIVE -> "Hidden appDataFolder (drive.appdata)"
                ProviderPreset.WEBDAV -> {
                    val host = runCatching { java.net.URI(config.endpointUrl).host }
                        .getOrNull()
                        ?.takeIf { it.isNotBlank() }
                        ?: config.endpointUrl
                    if (config.bucketName.isNotBlank()) "$host / ${config.bucketName}" else host
                }
                else -> "${config.bucketName} • ${config.region}"
            }

            override suspend fun changePassphrase(newPassphrase: CharArray): CipherSiloResult<Unit> =
                repository.rotatePassphrase(newPassphrase)

            override suspend fun lockVaultNow() {
                repository.cancelActiveManualSync()
                DownloadWorkerRegistry.runner = null
                DownloadWorkerRegistry.onWorkerStopped = null
                DownloadWorkerRegistry.onPauseAction = null
                DownloadWorkerRegistry.onCancelAction = null
                workScheduler.cancelImmediateSync()
                clearAllMediaPreviews()
                val bioEnabled = prefsFlow.value.biometricLockEnabled
                if (bioEnabled) {
                    activeMasterKey?.let { secretStore.saveCachedMasterKey(it) }
                } else {
                    secretStore.clearCachedMasterKey()
                }
                activeMasterKey?.close()
                activeMasterKey = null
                activeBackupPipeline = null
                val canBio = bioEnabled && secretStore.loadCachedMasterKey() != null
                _sessionState.value = SessionState.Locked(config, canUnlockWithBiometric = canBio)
            }

            override suspend fun disconnectBucket() {
                BackupWorkerRegistry.runner = null
                BackupWorkerRegistry.onWorkerStopped = null
                BackupWorkerRegistry.onPauseAction = null
                BackupWorkerRegistry.onCancelAction = null
                DownloadWorkerRegistry.runner = null
                DownloadWorkerRegistry.onWorkerStopped = null
                DownloadWorkerRegistry.onPauseAction = null
                DownloadWorkerRegistry.onCancelAction = null
                workScheduler.cancelImmediateSync()
                clearAllMediaPreviews()
                cloudThumbnailSource.clearCache()
                if (config.preset == ProviderPreset.GOOGLE_DRIVE) {
                    val tokenClient = OkHttpGoogleDriveTokenClient()
                    val tokenToRevoke = config.credentials.secretAccessKey
                        .ifBlank { config.credentials.sessionToken.orEmpty() }
                    if (tokenToRevoke.isNotBlank()) {
                        runCatching { tokenClient.revokeToken(tokenToRevoke) }
                    }
                }
                activeMasterKey?.close()
                activeMasterKey = null
                pendingMasterKey?.close()
                pendingMasterKey = null
                pendingConfig = null
                secretStore.clearAll()
                localStore.clearIndexForRebuild()
                _sessionState.value = SessionState.NeedsOnboarding
            }

            override fun exportRedactedUsageReport(summary: UsageSummary): String =
                formatRedactedUsageReport(
                    summary = summary,
                    flavor = BuildConfig.DISTRIBUTION_FLAVOR,
                    versionName = BuildConfig.VERSION_NAME,
                    isWebDav = config.preset == ProviderPreset.WEBDAV,
                    isGoogleDrive = config.preset == ProviderPreset.GOOGLE_DRIVE
                )

            override fun clearThumbnailCache() {
                cloudThumbnailSource.clearCache()
            }

            override suspend fun backfillMissingThumbnails(
                onProgress: (processed: Int, total: Int, generated: Int) -> Unit
            ): CipherSiloResult<String> = when (
                val res = repository.backfillMissingThumbnails(onProgress)
            ) {
                is CipherSiloResult.Success -> {
                    val r = res.value
                    val msg = if (r.scanned == 0) {
                        "All local photos & videos already have thumbnails."
                    } else {
                        "Generated ${r.generated} of ${r.scanned} thumbnail(s)" +
                            if (r.failed > 0) " (${r.failed} skipped)." else "."
                    }
                    CipherSiloResult.Success(msg)
                }
                is CipherSiloResult.Failure -> res
            }
        }

        return SessionState.Unlocked(
            bucketConfig = config,
            localDeviceId = deviceId,
            repository = repository,
            previewSource = previewSource,
            cloudThumbnailSource = cloudThumbnailSource,
            prefsGateway = prefsGateway,
            settingsGateway = settingsGateway
        )
    }

    private fun bootstrapperFor(config: BucketConfig): VaultBootstrapper = VaultBootstrapper(
        storage = storageProviderFor(config),
        crypto = crypto,
        localStore = localStore,
        secretStore = secretStore,
        appVersion = BuildConfig.VERSION_NAME
    )

    fun createGoogleDriveAuthBridge(
        onOpenBrowserUrl: (String) -> Unit
    ): GoogleDriveAuthBridge = object : GoogleDriveAuthBridge {
        override suspend fun signInWithBrowser(
            clientId: String,
            clientSecret: String?
        ): CipherSiloResult<GoogleDriveAuthResult> {
            val cleanSecret = clientSecret?.trim()?.takeIf { it.isNotEmpty() }
            val pkce = GoogleDriveOAuthHelper.generatePkce()
            val callbackServer = try {
                LoopbackOAuthCallbackServer()
            } catch (t: Throwable) {
                return CipherSiloResult.Failure(
                    CipherSiloError.StorageError.IoFailure(
                        "Unable to start local OAuth callback listener.",
                        t
                    )
                )
            }
            return callbackServer.use { server ->
                val authUrl = GoogleDriveOAuthHelper.buildAuthorizationUrl(
                    clientId = clientId,
                    redirectUri = server.redirectUri,
                    pkce = pkce
                )
                onOpenBrowserUrl(authUrl)
                val codeRes = server.awaitAuthorizationCode(expectedState = pkce.state)
                val code = when (codeRes) {
                    is CipherSiloResult.Success -> codeRes.value
                    is CipherSiloResult.Failure -> return@use codeRes
                }
                val tokenClient = OkHttpGoogleDriveTokenClient()
                when (
                    val tokens = tokenClient.exchangeAuthorizationCode(
                        clientId = clientId,
                        code = code,
                        codeVerifier = pkce.codeVerifier,
                        redirectUri = server.redirectUri,
                        clientSecret = cleanSecret
                    )
                ) {
                    is CipherSiloResult.Success -> CipherSiloResult.Success(
                        GoogleDriveAuthResult(
                            clientId = clientId,
                            accessToken = tokens.value.accessToken,
                            refreshToken = tokens.value.refreshToken.orEmpty(),
                            clientSecret = cleanSecret
                        )
                    )
                    is CipherSiloResult.Failure -> tokens
                }
            }
        }
    }

    private fun storageProviderFor(config: BucketConfig): StorageProvider =
        when (config.preset) {
            ProviderPreset.GOOGLE_DRIVE -> GoogleDriveStorageProvider(
                config = config,
                onTokensUpdated = { newAccess, newRefresh ->
                    val current = secretStore.loadBucketConfig() ?: config
                    if (current.preset == ProviderPreset.GOOGLE_DRIVE) {
                        val updated = current.copy(
                            credentials = current.credentials.copy(
                                sessionToken = newAccess,
                                secretAccessKey = newRefresh ?: current.credentials.secretAccessKey
                            )
                        )
                        secretStore.saveBucketConfig(updated)
                    }
                },
                onUsageEvent = { event ->
                    appScope.launch {
                        localStore.appendUsageEvent(event)
                    }
                }
            )
            ProviderPreset.WEBDAV -> WebDavStorageProvider(
                config = config,
                allowInsecureHttp = BuildConfig.DEBUG,
                onUsageEvent = { event ->
                    appScope.launch {
                        localStore.appendUsageEvent(event)
                    }
                }
            )
            else -> OkHttpS3StorageProvider(
                config = config,
                onUsageEvent = { event ->
                    appScope.launch {
                        localStore.appendUsageEvent(event)
                    }
                }
            )
        }

    private fun replacePendingSession(config: BucketConfig, masterKey: MasterKey) {
        pendingMasterKey?.takeIf { it !== masterKey }?.close()
        pendingConfig = config
        pendingMasterKey = masterKey
    }

    private fun currentLockedConfig(): BucketConfig? = when (val state = _sessionState.value) {
        is SessionState.Locked -> state.bucketConfig
        is SessionState.Unlocked -> state.bucketConfig
        SessionState.NeedsOnboarding -> secretStore.loadBucketConfig()
    }

    private suspend fun countActiveLocalFiles(): Int =
        localStore.getAllFileRecordsIncludingDeleted().count { !it.file.isDeleted }

    private val uiPrefs = appContext.getSharedPreferences(AutoBackupWorker.UI_PREFS_NAME, Context.MODE_PRIVATE)
    private val _themeMode = MutableStateFlow(loadThemeMode())
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    private val _blockViewerScreenshots = MutableStateFlow(
        uiPrefs.getBoolean(KEY_BLOCK_VIEWER_SCREENSHOTS, false)
    )
    val blockViewerScreenshots: StateFlow<Boolean> = _blockViewerScreenshots.asStateFlow()

    private val _loadCloudThumbnailsOnMobileData = MutableStateFlow(
        uiPrefs.getBoolean(KEY_CLOUD_THUMBS_MOBILE_DATA, false)
    )
    val loadCloudThumbnailsOnMobileData: StateFlow<Boolean> = _loadCloudThumbnailsOnMobileData.asStateFlow()

    private val _lastBackgroundCheckAtEpochMs = MutableStateFlow(readLastBackgroundCheckAt())
    val lastBackgroundCheckAtEpochMs: StateFlow<Long?> = _lastBackgroundCheckAtEpochMs.asStateFlow()

    private val _savedReconciliationFolderCount = MutableStateFlow(0)
    val savedReconciliationFolderCount: StateFlow<Int> = _savedReconciliationFolderCount.asStateFlow()

    private val _reconciliationBannerDismissed = MutableStateFlow(
        uiPrefs.getBoolean(KEY_RECONCILIATION_BANNER_DISMISSED, false)
    )
    val reconciliationBannerDismissed: StateFlow<Boolean> = _reconciliationBannerDismissed.asStateFlow()

    private val _customDownloadTreeUri = MutableStateFlow(
        uiPrefs.getString(KEY_CUSTOM_DOWNLOAD_TREE_URI, null)?.takeIf { it.isNotBlank() }
    )
    val customDownloadTreeUri: StateFlow<String?> = _customDownloadTreeUri.asStateFlow()

    init {
        BackupWorkerRegistry.onBackgroundCheckStarted = { epochMs ->
            _lastBackgroundCheckAtEpochMs.value = epochMs
        }
        // Durable background runner (Option A): uses the active unlocked session if present,
        // or ephemerally unwraps the Keystore-cached MasterKey strictly for the background
        // backup cycle and immediately zeros it in `use {}` while keeping the UI locked.
        BackupWorkerRegistry.runner = { onProgress ->
            val liveMk = activeMasterKey
            val livePipeline = activeBackupPipeline
            if (liveMk != null && livePipeline != null) {
                livePipeline.runBackupCycle(
                    masterKey = liveMk,
                    preferences = secretStore.loadSyncPreferences(),
                    onProgress = onProgress
                )
            } else {
                val config = secretStore.loadBucketConfig()
                val ephemeralMk = secretStore.loadCachedMasterKey()
                if (config == null || ephemeralMk == null) {
                    ephemeralMk?.close()
                    CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked)
                } else {
                    ephemeralMk.use { mk ->
                        val bgPipeline = BackupPipelineEngine(
                            storage = storageProviderFor(config),
                            crypto = crypto,
                            localStore = localStore,
                            mediaSource = mediaScanner,
                            localDeviceId = secretStore.getOrCreateDeviceId(),
                            deviceFriendlyName = deviceFriendlyName(),
                            appVersion = BuildConfig.VERSION_NAME,
                            constraintChecker = AndroidSyncConstraintChecker(appContext),
                            thumbnailGenerator = thumbnailGenerator
                        )
                        bgPipeline.runBackupCycle(
                            masterKey = mk,
                            preferences = secretStore.loadSyncPreferences(),
                            onProgress = onProgress
                        )
                    }
                }
            }
        }
        getActiveReconciliationSafTreeUris()
    }

    fun dismissReconciliationBanner() {
        uiPrefs.edit().putBoolean(KEY_RECONCILIATION_BANNER_DISMISSED, true).apply()
        _reconciliationBannerDismissed.value = true
    }

    fun resetReconciliationBannerDismissed() {
        uiPrefs.edit().putBoolean(KEY_RECONCILIATION_BANNER_DISMISSED, false).apply()
        _reconciliationBannerDismissed.value = false
    }

    fun setCustomDownloadTreeUri(treeUriString: String) {
        uiPrefs.edit().putString(KEY_CUSTOM_DOWNLOAD_TREE_URI, treeUriString).apply()
        _customDownloadTreeUri.value = treeUriString
    }

    suspend fun resetCustomDownloadTreeUri() {
        val previous = _customDownloadTreeUri.value
        uiPrefs.edit().remove(KEY_CUSTOM_DOWNLOAD_TREE_URI).apply()
        _customDownloadTreeUri.value = null
        if (previous.isNullOrBlank()) return
        val usedByReconciliation = previous in getActiveReconciliationSafTreeUris()
        val usedByBackupRules = runCatching {
            localStore.getBackupRules().any { it.sourceIdentifier == previous }
        }.getOrDefault(true)
        if (!usedByReconciliation && !usedByBackupRules) {
            runCatching {
                appContext.contentResolver.releasePersistableUriPermission(
                    android.net.Uri.parse(previous),
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
        }
    }

    private fun handleCustomDownloadFolderFallback(staleUri: String) {
        if (_customDownloadTreeUri.value == staleUri) {
            uiPrefs.edit().remove(KEY_CUSTOM_DOWNLOAD_TREE_URI).apply()
            _customDownloadTreeUri.value = null
        }
        _downloadEvents.tryEmit(
            "Custom download folder unavailable — saved to default CipherSilo folder"
        )
    }

    fun getAllReadableReconciliationSafTreeUris(): List<String> {
        val uris = LinkedHashSet(getActiveReconciliationSafTreeUris())
        val customUri = _customDownloadTreeUri.value
        if (!customUri.isNullOrBlank()) {
            val hasRead = runCatching {
                appContext.contentResolver.persistedUriPermissions.any {
                    it.uri.toString() == customUri && it.isReadPermission
                }
            }.getOrDefault(false)
            if (hasRead) {
                uris.add(customUri)
            }
        }
        return uris.toList()
    }

    fun getActiveReconciliationSafTreeUris(): List<String> {
        val persisted = uiPrefs.getStringSet(KEY_RECONCILIATION_SAF_TREE_URIS, emptySet())
            ?.toCollection(LinkedHashSet())
            ?: linkedSetOf()
        if (persisted.isEmpty()) {
            _savedReconciliationFolderCount.value = 0
            return emptyList()
        }
        val grantedReadUris = runCatching {
            appContext.contentResolver.persistedUriPermissions
                .filter { it.isReadPermission }
                .map { it.uri.toString() }
                .toSet()
        }.getOrDefault(emptySet())
        val active = persisted.filter { it in grantedReadUris }
        if (active.size != persisted.size) {
            uiPrefs.edit().putStringSet(KEY_RECONCILIATION_SAF_TREE_URIS, LinkedHashSet(active)).apply()
        }
        _savedReconciliationFolderCount.value = active.size
        return active
    }

    fun addReconciliationSafTreeUri(treeUriString: String) {
        val current = LinkedHashSet(getActiveReconciliationSafTreeUris())
        if (current.add(treeUriString)) {
            uiPrefs.edit().putStringSet(KEY_RECONCILIATION_SAF_TREE_URIS, current).apply()
            _savedReconciliationFolderCount.value = current.size
        }
    }

    fun refreshLastBackgroundCheckAt() {
        _lastBackgroundCheckAtEpochMs.value = readLastBackgroundCheckAt()
    }

    private fun readLastBackgroundCheckAt(): Long? =
        uiPrefs.getLong(AutoBackupWorker.KEY_LAST_BACKGROUND_CHECK_AT, 0L).takeIf { it > 0L }

    fun setThemeMode(mode: ThemeMode) {
        uiPrefs.edit().putString(KEY_THEME_MODE, mode.name).apply()
        _themeMode.value = mode
    }

    fun setBlockViewerScreenshots(enabled: Boolean) {
        uiPrefs.edit().putBoolean(KEY_BLOCK_VIEWER_SCREENSHOTS, enabled).apply()
        _blockViewerScreenshots.value = enabled
    }

    fun setLoadCloudThumbnailsOnMobileData(enabled: Boolean) {
        uiPrefs.edit().putBoolean(KEY_CLOUD_THUMBS_MOBILE_DATA, enabled).apply()
        _loadCloudThumbnailsOnMobileData.value = enabled
    }

    private fun loadThemeMode(): ThemeMode {
        val raw = uiPrefs.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.name)
        return ThemeMode.entries.firstOrNull { it.name == raw } ?: ThemeMode.SYSTEM
    }

    private fun deviceFriendlyName(): String =
        "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android Device" }

    companion object {
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_BLOCK_VIEWER_SCREENSHOTS = "block_viewer_screenshots"
        private const val KEY_CLOUD_THUMBS_MOBILE_DATA = "cloud_thumbs_mobile_data"
        private const val KEY_RECONCILIATION_SAF_TREE_URIS = "reconciliation_saf_tree_uris"
        private const val KEY_RECONCILIATION_BANNER_DISMISSED = "reconciliation_banner_dismissed"
        private const val KEY_CUSTOM_DOWNLOAD_TREE_URI = "custom_download_tree_uri"
    }
}
