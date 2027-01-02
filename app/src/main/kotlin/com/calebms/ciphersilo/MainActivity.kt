package com.calebms.ciphersilo

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SpaceDashboard
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SpaceDashboard
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusEvent
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentActivity
import com.calebms.ciphersilo.core.model.BackupSourceType
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.PreviewLoadState
import com.calebms.ciphersilo.core.model.ThemeMode
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.sync.VaultBootstrapper
import com.calebms.ciphersilo.core.sync.formatSafTreeDisplayName
import com.calebms.ciphersilo.feature.dashboard.DashboardController
import com.calebms.ciphersilo.feature.dashboard.DashboardScreen
import com.calebms.ciphersilo.feature.onboarding.AndroidCredentialManagerBridge
import com.calebms.ciphersilo.feature.onboarding.OnboardingController
import com.calebms.ciphersilo.feature.onboarding.OnboardingFlow
import com.calebms.ciphersilo.feature.rules.AppAboutInfo
import com.calebms.ciphersilo.feature.rules.BackupRulesScreen
import com.calebms.ciphersilo.feature.rules.RulesController
import com.calebms.ciphersilo.feature.rules.SettingsController
import com.calebms.ciphersilo.feature.rules.SettingsScreen
import com.calebms.ciphersilo.feature.vault.AudioPlayerOverlay
import com.calebms.ciphersilo.feature.vault.MarkdownViewerOverlay
import com.calebms.ciphersilo.feature.vault.PdfViewerOverlay
import com.calebms.ciphersilo.feature.vault.PhotoViewerOverlay
import com.calebms.ciphersilo.feature.vault.TextViewerOverlay
import com.calebms.ciphersilo.feature.vault.VaultBrowserController
import com.calebms.ciphersilo.feature.vault.VaultScreen
import com.calebms.ciphersilo.feature.vault.VideoPlayerOverlay
import com.calebms.ciphersilo.ui.theme.CipherSiloTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : FragmentActivity() {

    private lateinit var container: AppContainer
    private val notificationsEnabledFlow = MutableStateFlow(false)
    private val hasMediaPermissionFlow = MutableStateFlow(false)
    private val hasAllFilesAccessFlow = MutableStateFlow(false)
    private var lastBackgroundedElapsedMs: Long = 0L
    private var suppressNextAutoLock: Boolean = false
    private var isMediaViewerOpen: Boolean = false
    private var isExternalFileHandoffActive: Boolean = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshNotificationStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        container = (application as CipherSiloApplication).container
        refreshNotificationStatus()
        refreshMediaPermissionStatus()
        refreshAllFilesAccessStatus()

        val aboutInfo = AppAboutInfo(
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            flavorLabel = if (BuildConfig.IS_FOSS) "FOSS" else "Google Play",
            isPlayFlavor = !BuildConfig.IS_FOSS
        )

        setContent {
            val themeMode by container.themeMode.collectAsState()
            val blockViewerScreenshots by container.blockViewerScreenshots.collectAsState()
            val loadCloudThumbnailsOnMobileData by container.loadCloudThumbnailsOnMobileData.collectAsState()
            val lastBackgroundCheckAtEpochMs by container.lastBackgroundCheckAtEpochMs.collectAsState()
            val savedReconciliationFolderCount by container.savedReconciliationFolderCount.collectAsState()
            val reconciliationBannerDismissed by container.reconciliationBannerDismissed.collectAsState()
            val customDownloadTreeUri by container.customDownloadTreeUri.collectAsState()
            val systemDark = isSystemInDarkTheme()
            val useDarkTheme = when (themeMode) {
                ThemeMode.SYSTEM -> systemDark
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
            }

            LaunchedEffect(useDarkTheme) {
                val barStyle = if (useDarkTheme) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
            }

            CipherSiloTheme(darkTheme = useDarkTheme) {
                val session by container.sessionState.collectAsState()
                val notificationsEnabled by notificationsEnabledFlow.collectAsState()
                val hasMediaPermission by hasMediaPermissionFlow.collectAsState()
                val hasAllFilesAccess by hasAllFilesAccessFlow.collectAsState()
                val rootSnackbarHost = remember { SnackbarHostState() }
                val uiScope = rememberCoroutineScope()
                val showSnackbar: (String) -> Unit = { message ->
                    uiScope.launch {
                        rootSnackbarHost.currentSnackbarData?.dismiss()
                        rootSnackbarHost.showSnackbar(message)
                    }
                }
                val showUndoSnackbar: (String, String, () -> Unit) -> Unit = { message, actionLabel, onAction ->
                    uiScope.launch {
                        rootSnackbarHost.currentSnackbarData?.dismiss()
                        val result = rootSnackbarHost.showSnackbar(
                            message = message,
                            actionLabel = actionLabel,
                            duration = SnackbarDuration.Long
                        )
                        if (result == SnackbarResult.ActionPerformed) {
                            onAction()
                        }
                    }
                }

                LaunchedEffect(Unit) {
                    container.downloadEvents.collect { msg ->
                        showSnackbar(msg)
                    }
                }

                var pendingScanAfterPermission by remember { mutableStateOf(false) }

                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    refreshNotificationStatus()
                    val nowHasMedia = refreshMediaPermissionStatus()
                    val shouldReportScan = pendingScanAfterPermission
                    pendingScanAfterPermission = false
                    if (nowHasMedia) {
                        val unlocked = container.sessionState.value as? SessionState.Unlocked
                        if (unlocked != null) {
                            uiScope.launch {
                                val res = unlocked.repository.reconcileLocalMedia()
                                if (shouldReportScan && res is CipherSiloResult.Success) {
                                    val s = res.value
                                    val msg = when {
                                        s.matchedCount > 0 -> {
                                            val noun = if (s.matchedCount == 1) "file" else "files"
                                            "Matched ${s.matchedCount} $noun on this device."
                                        }
                                        s.remainingCloudOnlyCount == 0 -> "All files are already saved on this device."
                                        else -> "No matching files found on this device."
                                    }
                                    showSnackbar(msg)
                                }
                            }
                        }
                    } else if (shouldReportScan) {
                        showSnackbar("Media permission is required to scan files on this device.")
                    }
                }

                val requestMediaPermissions: () -> Unit = {
                    val permissions = buildList {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            add(Manifest.permission.READ_MEDIA_IMAGES)
                            add(Manifest.permission.READ_MEDIA_VIDEO)
                            add(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            add(Manifest.permission.READ_EXTERNAL_STORAGE)
                        }
                    }
                    permissionLauncher.launch(permissions.toTypedArray())
                }

                when (val current = session) {
                    SessionState.NeedsOnboarding -> {
                        val onboardingController = remember {
                            OnboardingController(
                                gateway = container.onboardingGateway,
                                credentialBridge = AndroidCredentialManagerBridge(this@MainActivity),
                                allowInsecureWebDavHttp = BuildConfig.DEBUG,
                                googleDriveAuthBridge = container.createGoogleDriveAuthBridge { url ->
                                    runOnUiThread {
                                        suppressNextAutoLock = true
                                        openExternalUrl(url, showSnackbar)
                                    }
                                },
                                defaultGoogleDriveClientId = BuildConfig.GOOGLE_DRIVE_CLIENT_ID,
                                defaultGoogleDriveClientSecret = BuildConfig.GOOGLE_DRIVE_CLIENT_SECRET
                            )
                        }
                        Scaffold(
                            contentWindowInsets = WindowInsets.safeDrawing.exclude(WindowInsets.ime),
                            containerColor = MaterialTheme.colorScheme.background,
                            snackbarHost = { CipherSiloSnackbarHost(rootSnackbarHost) }
                        ) { innerPadding ->
                            OnboardingFlow(
                                controller = onboardingController,
                                onOpenUrl = { url -> openExternalUrl(url, showSnackbar) },
                                onFinished = { enableAutoBackup ->
                                    requestMediaPermissions()
                                    container.completeOnboarding(triggerInitialSync = enableAutoBackup)
                                },
                                modifier = Modifier.padding(innerPadding),
                                onShowSnackbar = showSnackbar
                            )
                        }
                    }

                    is SessionState.Locked -> {
                        LaunchedEffect(current, current.canUnlockWithBiometric) {
                            if (current.canUnlockWithBiometric && canAuthenticateWithBiometrics()) {
                                authenticateWithBiometrics(
                                    title = "Unlock CipherSilo",
                                    subtitle = "Verify your identity to access your encrypted vault",
                                    onSuccess = { container.unlockWithBiometricVerified() },
                                    onFailure = { /* User may retry biometrics or use passphrase fallback. */ }
                                )
                            }
                        }
                        Scaffold(
                            contentWindowInsets = WindowInsets.safeDrawing.exclude(WindowInsets.ime),
                            containerColor = MaterialTheme.colorScheme.background,
                            snackbarHost = { CipherSiloSnackbarHost(rootSnackbarHost) }
                        ) { innerPadding ->
                            val lockedConfig = current.bucketConfig
                            val lockedSummary = when {
                                lockedConfig.preset.isGoogleDrive ->
                                    "${lockedConfig.preset.displayName} • Hidden appDataFolder"
                                lockedConfig.preset.isWebDav -> {
                                    val host = runCatching { java.net.URI(lockedConfig.endpointUrl).host }
                                        .getOrNull()
                                        ?.takeIf { it.isNotBlank() }
                                        ?: "WebDAV"
                                    if (lockedConfig.bucketName.isNotBlank()) {
                                        "${lockedConfig.preset.displayName} • $host/${lockedConfig.bucketName}"
                                    } else {
                                        "${lockedConfig.preset.displayName} • $host"
                                    }
                                }
                                else ->
                                    "${lockedConfig.preset.displayName} • ${lockedConfig.bucketName} (${lockedConfig.region})"
                            }
                            VaultLockedScreen(
                                bucketSummary = lockedSummary,
                                canUnlockWithBiometric = current.canUnlockWithBiometric,
                                onTriggerBiometricUnlock = {
                                    if (!canAuthenticateWithBiometrics()) {
                                        showSnackbar("No fingerprint or screen lock enrolled. Unlock with your Vault Passphrase.")
                                    } else {
                                        authenticateWithBiometrics(
                                            title = "Unlock CipherSilo",
                                            subtitle = "Verify your identity to access your encrypted vault",
                                            onSuccess = { container.unlockWithBiometricVerified() },
                                            onFailure = { msg -> showSnackbar(msg) }
                                        )
                                    }
                                },
                                onUseSavedPassphrase = {
                                    suppressNextAutoLock = true
                                    AndroidCredentialManagerBridge(this@MainActivity).getSavedPassphrase()?.passphrase
                                },
                                onUnlockWithPassphrase = { pass ->
                                    val chars = pass.toCharArray()
                                    try {
                                        container.unlockLockedVaultWithPassphrase(chars)
                                    } finally {
                                        chars.fill('\u0000')
                                    }
                                },
                                onUnlockWithRecoveryKey = { words ->
                                    container.unlockLockedVaultWithRecoveryKey(words)
                                },
                                modifier = Modifier.padding(innerPadding)
                            )
                        }
                    }

                    is SessionState.Unlocked -> {
                        UnlockedAppShell(
                            session = current,
                            snackbarHostState = rootSnackbarHost,
                            showSnackbar = showSnackbar,
                            showUndoSnackbar = showUndoSnackbar,
                            notificationsEnabled = notificationsEnabled,
                            hasMediaPermission = hasMediaPermission,
                            hasAllFilesAccess = hasAllFilesAccess,
                            savedReconciliationFolderCount = savedReconciliationFolderCount,
                            isScanBannerDismissed = reconciliationBannerDismissed,
                            onDismissScanBanner = { container.dismissReconciliationBanner() },
                            onSaveReconciliationFolder = { uriString ->
                                container.addReconciliationSafTreeUri(uriString)
                            },
                            customDownloadTreeUri = customDownloadTreeUri,
                            onSaveCustomDownloadFolder = { treeUri ->
                                val perms = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                                val took = runCatching {
                                    contentResolver.takePersistableUriPermission(treeUri, perms)
                                    true
                                }.getOrDefault(false)
                                if (took) {
                                    val uriStr = treeUri.toString()
                                    container.setCustomDownloadTreeUri(uriStr)
                                    showSnackbar("Download location set to ${formatSafTreeDisplayName(uriStr)}")
                                } else {
                                    showSnackbar("Unable to save folder permission. Please select a subfolder instead.")
                                }
                            },
                            onResetCustomDownloadFolder = { scope ->
                                scope.launch {
                                    container.resetCustomDownloadTreeUri()
                                    showSnackbar("Download location reset to CipherSilo folders (Default).")
                                }
                            },
                            onRequestMediaPermissionAndScan = {
                                pendingScanAfterPermission = true
                                suppressNextAutoLock = true
                                requestMediaPermissions()
                            },
                            themeMode = themeMode,
                            useDarkTheme = useDarkTheme,
                            onSelectThemeMode = { container.setThemeMode(it) },
                            blockViewerScreenshots = blockViewerScreenshots,
                            onToggleBlockViewerScreenshots = { container.setBlockViewerScreenshots(it) },
                            loadCloudThumbnailsOnMobileData = loadCloudThumbnailsOnMobileData,
                            onToggleCloudThumbnailsOnMobileData = { container.setLoadCloudThumbnailsOnMobileData(it) },
                            lastBackgroundCheckAtEpochMs = lastBackgroundCheckAtEpochMs,
                            onOpenAppBatterySettings = {
                                suppressNextAutoLock = true
                                openAppDetailsSettings(showSnackbar)
                            },
                            onMediaViewerOpenChanged = { open -> isMediaViewerOpen = open },
                            aboutInfo = aboutInfo,
                            onOpenUrl = { url -> openExternalUrl(url, showSnackbar) },
                            onRateOnPlay = { openPlayStoreListing(showSnackbar) },
                            onConfigureNotifications = {
                                suppressNextAutoLock = true
                                handleConfigureNotifications(showSnackbar)
                            },
                            onRequestBiometricToggle = { requested, settingsController, scope ->
                                handleBiometricToggle(requested, settingsController, scope)
                            },
                            onBeforeExternalLaunch = { suppressNextAutoLock = true },
                            onTakePersistableReadPermission = { uri ->
                                runCatching {
                                    contentResolver.takePersistableUriPermission(
                                        uri,
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                                    )
                                }
                            },
                            onOpenLocalFile = { uriString ->
                                suppressNextAutoLock = true
                                openLocalFile(uriString, showSnackbar)
                            },
                            onOpenFileWithChooser = { file, readyUriString ->
                                openFileWithChooser(file, readyUriString, showSnackbar)
                            },
                            onAddRootDownloadsRule = { rulesController, scope ->
                                suppressNextAutoLock = true
                                handleAddRootDownloadsRule(rulesController, scope, showSnackbar)
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val elapsed = SystemClock.elapsedRealtime()
        if (!suppressNextAutoLock &&
            container.isBiometricLockEnabled() &&
            lastBackgroundedElapsedMs > 0L &&
            (elapsed - lastBackgroundedElapsedMs) >= BIOMETRIC_RESUME_GRACE_MS
        ) {
            container.lockForBiometricResume()
        }
    }

    override fun onResume() {
        super.onResume()
        val returnedFromHandoff = isExternalFileHandoffActive
        isExternalFileHandoffActive = false
        suppressNextAutoLock = false
        refreshNotificationStatus()
        refreshMediaPermissionStatus()
        refreshAllFilesAccessStatus()
        container.refreshLastBackgroundCheckAt()
        container.getActiveReconciliationSafTreeUris()
        if (returnedFromHandoff && !isMediaViewerOpen) {
            container.clearAllMediaPreviews()
        }
    }

    override fun onStop() {
        super.onStop()
        lastBackgroundedElapsedMs = SystemClock.elapsedRealtime()
        if (!isExternalFileHandoffActive && (!isMediaViewerOpen || container.isBiometricLockEnabled())) {
            container.clearAllMediaPreviews()
        }
    }

    private fun biometricAuthenticators(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        } else {
            BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        }

    private fun canAuthenticateWithBiometrics(): Boolean =
        BiometricManager.from(this).canAuthenticate(biometricAuthenticators()) == BiometricManager.BIOMETRIC_SUCCESS

    private fun authenticateWithBiometrics(
        title: String,
        subtitle: String,
        onSuccess: () -> Unit,
        onFailure: (String) -> Unit
    ) {
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (errorCode != BiometricPrompt.ERROR_USER_CANCELED &&
                        errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON &&
                        errorCode != BiometricPrompt.ERROR_CANCELED
                    ) {
                        onFailure(errString.toString())
                    }
                }
            }
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(biometricAuthenticators())
            .build()
        prompt.authenticate(info)
    }

    private fun handleBiometricToggle(
        requestedEnabled: Boolean,
        settingsController: SettingsController,
        scope: kotlinx.coroutines.CoroutineScope
    ) {
        if (!requestedEnabled) {
            scope.launch { settingsController.toggleBiometricLock(false) }
            return
        }
        if (!canAuthenticateWithBiometrics()) {
            settingsController.reportStatus(
                "No fingerprint or device screen lock is enrolled. Set up a screen lock in Android Settings first."
            )
            return
        }
        authenticateWithBiometrics(
            title = "Enable Biometric App Lock",
            subtitle = "Confirm your identity to lock CipherSilo automatically",
            onSuccess = {
                container.ensureMasterKeyCachedForBiometric()
                scope.launch {
                    settingsController.toggleBiometricLock(true)
                    settingsController.reportStatus("Biometric App Lock enabled.")
                }
            },
            onFailure = { msg ->
                settingsController.reportStatus("Biometric lock not enabled: $msg")
            }
        )
    }

    private fun refreshNotificationStatus() {
        val managerEnabled = NotificationManagerCompat.from(this).areNotificationsEnabled()
        val runtimeGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        notificationsEnabledFlow.value = managerEnabled && runtimeGranted
    }

    private fun refreshMediaPermissionStatus(): Boolean {
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
        hasMediaPermissionFlow.value = granted
        return granted
    }

    private fun refreshAllFilesAccessStatus() {
        hasAllFilesAccessFlow.value = BuildConfig.ALLOW_ALL_FILES_ACCESS && (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
            )
    }

    private fun handleConfigureNotifications(showSnackbar: (String) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationsEnabledFlow.value) {
            val prefs = getSharedPreferences("ciphersilo_ui_prefs", Context.MODE_PRIVATE)
            val askedOnce = prefs.getBoolean("asked_notifications_once", false)
            val canRequest = !askedOnce || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
            if (canRequest) {
                prefs.edit().putBoolean("asked_notifications_once", true).apply()
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        openAppNotificationSettings(showSnackbar)
    }

    private fun openAppNotificationSettings(showSnackbar: (String) -> Unit) {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
        }
        runCatching { startActivity(intent) }
            .onFailure {
                val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
                runCatching { startActivity(fallback) }
                    .onFailure { showSnackbar("Unable to open notification settings.") }
            }
    }

    private fun openAppDetailsSettings(showSnackbar: (String) -> Unit) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching { startActivity(intent) }
            .onFailure { showSnackbar("Unable to open app settings.") }
    }

    private fun openExternalUrl(url: String, showSnackbar: (String) -> Unit) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        runCatching { startActivity(intent) }
            .onFailure { showSnackbar("No app available to open link.") }
    }

    private fun openPlayStoreListing(showSnackbar: (String) -> Unit) {
        val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$PRODUCTION_APPLICATION_ID"))
        runCatching { startActivity(marketIntent) }
            .onFailure {
                val webIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=$PRODUCTION_APPLICATION_ID")
                )
                runCatching { startActivity(webIntent) }
                    .onFailure { showSnackbar("No app available to open link.") }
            }
    }

    private fun openLocalFile(uriString: String, showSnackbar: (String) -> Unit) {
        val uri = Uri.parse(uriString)
        val shareUri = wrapFileUriIfNeeded(uri)
        val mimeType = runCatching { contentResolver.getType(shareUri) }.getOrNull() ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(shareUri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(intent) }
            .onFailure { showSnackbar("Unable to open local file.") }
    }

    private fun openFileWithChooser(
        file: VaultFile,
        readyUriString: String?,
        showSnackbar: (String) -> Unit
    ) {
        val sourceUriString = readyUriString ?: file.localUri
        if (sourceUriString.isNullOrBlank()) {
            showSnackbar("File is not available to open yet.")
            return
        }
        val shareUri = runCatching {
            wrapFileUriIfNeeded(Uri.parse(sourceUriString))
        }.getOrElse {
            showSnackbar("Unable to share this file securely.")
            return
        }
        val resolvedMime = resolveShareMimeType(shareUri, file)
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(shareUri, resolvedMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(viewIntent, "Open ${file.displayName} with")
        suppressNextAutoLock = true
        isExternalFileHandoffActive = true
        runCatching { startActivity(chooser) }
            .onFailure {
                isExternalFileHandoffActive = false
                showSnackbar("No app available to open this file.")
            }
    }

    private fun wrapFileUriIfNeeded(uri: Uri): Uri =
        if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", File(uri.path!!))
        } else {
            uri
        }

    private fun resolveShareMimeType(shareUri: Uri, file: VaultFile): String {
        val fromResolver = runCatching { contentResolver.getType(shareUri) }.getOrNull()
        if (!fromResolver.isNullOrBlank() && fromResolver != "application/octet-stream") {
            return fromResolver
        }
        val fromFile = file.mimeType.trim()
        if (fromFile.isNotEmpty() && fromFile != "application/octet-stream") {
            return fromFile
        }
        return when (file.displayName.substringAfterLast('.', "").trim().lowercase()) {
            "pdf" -> "application/pdf"
            "md", "markdown" -> "text/markdown"
            "txt", "log", "ini", "conf", "toml", "kt", "rs", "py", "sh", "ts", "yml", "yaml" -> "text/plain"
            "json" -> "application/json"
            "csv" -> "text/csv"
            "xml" -> "application/xml"
            "js" -> "application/javascript"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "doc" -> "application/msword"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "ppt" -> "application/vnd.ms-powerpoint"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "xls" -> "application/vnd.ms-excel"
            "odt" -> "application/vnd.oasis.opendocument.text"
            "ods" -> "application/vnd.oasis.opendocument.spreadsheet"
            "odp" -> "application/vnd.oasis.opendocument.presentation"
            "rtf" -> "application/rtf"
            "epub" -> "application/epub+zip"
            "zip" -> "application/zip"
            else -> "*/*"
        }
    }

    private fun handleAddRootDownloadsRule(
        rulesController: RulesController,
        scope: kotlinx.coroutines.CoroutineScope,
        showSnackbar: (String) -> Unit
    ) {
        if (!BuildConfig.ALLOW_ALL_FILES_ACCESS) {
            showSnackbar("Direct filesystem access is only available in the FOSS build.")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            val intent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName")
            )
            runCatching { startActivity(intent) }
                .onFailure {
                    runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                        .onFailure { showSnackbar("Unable to open All Files Access settings.") }
                }
            showSnackbar("Grant All Files Access, then tap again to add Downloads.")
            return
        }
        val downloadsPath = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS
        ).absolutePath
        scope.launch {
            rulesController.addCustomRule(
                sourceType = BackupSourceType.FS_PATH,
                sourceIdentifier = downloadsPath,
                sourceLabel = "Downloads",
                targetFolderId = VaultBootstrapper.MAIN_ROOT_FOLDER_ID,
                includeVideos = true
            )
        }
    }

    companion object {
        private const val BIOMETRIC_RESUME_GRACE_MS = 3_000L
        private const val PRODUCTION_APPLICATION_ID = "com.calebms.ciphersilo"
    }
}

private data class NavTabItem(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
)

@Composable
private fun CipherSiloSnackbarHost(hostState: SnackbarHostState) {
    SnackbarHost(hostState = hostState) { data ->
        Surface(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Snackbar(
                snackbarData = data,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
                actionColor = MaterialTheme.colorScheme.primary,
                shape = RoundedCornerShape(14.dp)
            )
        }
    }
}

@Composable
private fun UnlockedAppShell(
    session: SessionState.Unlocked,
    snackbarHostState: SnackbarHostState,
    showSnackbar: (String) -> Unit,
    showUndoSnackbar: (String, String, () -> Unit) -> Unit,
    notificationsEnabled: Boolean,
    hasMediaPermission: Boolean,
    hasAllFilesAccess: Boolean,
    savedReconciliationFolderCount: Int,
    isScanBannerDismissed: Boolean,
    onDismissScanBanner: () -> Unit,
    onSaveReconciliationFolder: (String) -> Unit,
    customDownloadTreeUri: String?,
    onSaveCustomDownloadFolder: (Uri) -> Unit,
    onResetCustomDownloadFolder: (kotlinx.coroutines.CoroutineScope) -> Unit,
    onRequestMediaPermissionAndScan: () -> Unit,
    themeMode: ThemeMode,
    useDarkTheme: Boolean,
    onSelectThemeMode: (ThemeMode) -> Unit,
    blockViewerScreenshots: Boolean,
    onToggleBlockViewerScreenshots: (Boolean) -> Unit,
    loadCloudThumbnailsOnMobileData: Boolean,
    onToggleCloudThumbnailsOnMobileData: (Boolean) -> Unit,
    lastBackgroundCheckAtEpochMs: Long?,
    onOpenAppBatterySettings: () -> Unit,
    onMediaViewerOpenChanged: (Boolean) -> Unit,
    aboutInfo: AppAboutInfo,
    onOpenUrl: (String) -> Unit,
    onRateOnPlay: () -> Unit,
    onConfigureNotifications: () -> Unit,
    onRequestBiometricToggle: (Boolean, SettingsController, kotlinx.coroutines.CoroutineScope) -> Unit,
    onBeforeExternalLaunch: () -> Unit,
    onTakePersistableReadPermission: (Uri) -> Unit,
    onOpenLocalFile: (String) -> Unit,
    onOpenFileWithChooser: (VaultFile, String?) -> Unit,
    onAddRootDownloadsRule: (RulesController, kotlinx.coroutines.CoroutineScope) -> Unit
) {
    val scope = rememberCoroutineScope()
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var activePhotoViewer by remember(session) { mutableStateOf<Pair<List<VaultFile>, String>?>(null) }
    var activeVideoPlayer by remember(session) { mutableStateOf<VaultFile?>(null) }
    var activeAudioPlayer by remember(session) { mutableStateOf<VaultFile?>(null) }
    var activePdfViewer by remember(session) { mutableStateOf<VaultFile?>(null) }
    var activeMarkdownViewer by remember(session) { mutableStateOf<VaultFile?>(null) }
    var activeTextViewer by remember(session) { mutableStateOf<VaultFile?>(null) }
    var pendingExternalOpenFile by remember(session) { mutableStateOf<VaultFile?>(null) }
    var pendingExternalOpenState by remember(session) { mutableStateOf<PreviewLoadState>(PreviewLoadState.Idle) }
    var pendingExternalOpenJob by remember(session) { mutableStateOf<Job?>(null) }

    val requestExternalOpen: (VaultFile, String?) -> Unit = { file, readyUriString ->
        val hasLocal = file.localPresenceState == LocalPresenceState.LOCAL_AND_BACKED_UP &&
            !file.localUri.isNullOrBlank()
        when {
            !readyUriString.isNullOrBlank() -> onOpenFileWithChooser(file, readyUriString)
            hasLocal -> onOpenFileWithChooser(file, file.localUri)
            else -> {
                val cached = session.previewSource.getCachedPreviewUri(file.fileId)
                if (cached != null) {
                    onOpenFileWithChooser(file, cached)
                } else {
                    pendingExternalOpenJob?.cancel()
                    pendingExternalOpenFile = file
                    pendingExternalOpenState = PreviewLoadState.Loading(0L, file.plainSizeBytes)
                    pendingExternalOpenJob = scope.launch {
                        session.previewSource.loadPreview(file).collect { state ->
                            pendingExternalOpenState = state
                            when (state) {
                                is PreviewLoadState.Ready -> {
                                    pendingExternalOpenFile = null
                                    pendingExternalOpenState = PreviewLoadState.Idle
                                    onOpenFileWithChooser(file, state.localFileUri)
                                }
                                is PreviewLoadState.Error -> {
                                    pendingExternalOpenFile = null
                                    pendingExternalOpenState = PreviewLoadState.Idle
                                    showSnackbar(state.message)
                                }
                                else -> Unit
                            }
                        }
                    }
                }
            }
        }
    }

    val dashboardController = remember(session) { DashboardController(session.repository) }
    val vaultController = remember(session) { VaultBrowserController(session.repository) }
    val allFolders by vaultController.allFolders.collectAsState(initial = emptyList())
    val rulesController = remember(session) {
        RulesController(
            repository = session.repository,
            prefsGateway = session.prefsGateway,
            allowAllFilesAccess = BuildConfig.ALLOW_ALL_FILES_ACCESS
        )
    }
    val settingsController = remember(session) {
        SettingsController(
            repository = session.repository,
            prefsGateway = session.prefsGateway,
            settingsGateway = session.settingsGateway
        )
    }

    val anyViewerOpen = activePhotoViewer != null ||
        activeVideoPlayer != null ||
        activeAudioPlayer != null ||
        activePdfViewer != null ||
        activeMarkdownViewer != null ||
        activeTextViewer != null
    LaunchedEffect(anyViewerOpen) {
        onMediaViewerOpenChanged(anyViewerOpen)
    }
    DisposableEffect(Unit) {
        onDispose { onMediaViewerOpenChanged(false) }
    }

    val manualFilesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach(onTakePersistableReadPermission)
            scope.launch {
                dashboardController.enqueueManualBackup(
                    localUris = uris.map { it.toString() },
                    targetFolderId = VaultBootstrapper.MAIN_ROOT_FOLDER_ID
                )
                dashboardController.syncNow()
            }
        }
    }

    val reconciliationFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            onTakePersistableReadPermission(treeUri)
            onSaveReconciliationFolder(treeUri.toString())
            scope.launch {
                vaultController.scanDeviceForLocalBackups(fromPickedFolder = true)
            }
        }
    }

    val settingsReconciliationFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            onTakePersistableReadPermission(treeUri)
            onSaveReconciliationFolder(treeUri.toString())
            scope.launch {
                settingsController.scanDeviceForLocalMatches(fromPickedFolder = true)
            }
        }
    }

    val customDownloadFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            onSaveCustomDownloadFolder(treeUri)
        }
    }

    val safTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            onTakePersistableReadPermission(treeUri)
            val label = runCatching {
                DocumentsContract.getTreeDocumentId(treeUri).substringAfterLast(':').ifBlank { "SAF Folder" }
            }.getOrDefault("SAF Folder")
            scope.launch {
                rulesController.addCustomRule(
                    sourceType = BackupSourceType.SAF_TREE,
                    sourceIdentifier = treeUri.toString(),
                    sourceLabel = label,
                    targetFolderId = VaultBootstrapper.MAIN_ROOT_FOLDER_ID
                )
            }
        }
    }

    val tabs = remember {
        listOf(
            NavTabItem("Dashboard", Icons.Rounded.SpaceDashboard, Icons.Outlined.SpaceDashboard),
            NavTabItem("Vault", Icons.Rounded.Folder, Icons.Outlined.Folder),
            NavTabItem("Rules", Icons.Rounded.Sync, Icons.Outlined.Sync),
            NavTabItem("Settings", Icons.Rounded.Settings, Icons.Outlined.Settings)
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing.exclude(WindowInsets.ime),
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { CipherSiloSnackbarHost(snackbarHostState) },
            bottomBar = {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    windowInsets = NavigationBarDefaults.windowInsets
                ) {
                    tabs.forEachIndexed { index, item ->
                        val isSelected = selectedTab == index
                        NavigationBarItem(
                            selected = isSelected,
                            onClick = { selectedTab = index },
                            icon = {
                                Icon(
                                    imageVector = if (isSelected) item.selectedIcon else item.unselectedIcon,
                                    contentDescription = item.label
                                )
                            },
                            label = { Text(item.label) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                selectedTextColor = MaterialTheme.colorScheme.primary,
                                indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        )
                    }
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                when (selectedTab) {
                    0 -> DashboardScreen(
                        controller = dashboardController,
                        bucketPreset = session.bucketConfig.preset,
                        onRequestManualFilePicker = {
                            onBeforeExternalLaunch()
                            manualFilesLauncher.launch(arrayOf("*/*"))
                        },
                        onShowSnackbar = showSnackbar,
                        onShowActionSnackbar = showUndoSnackbar
                    )
                    1 -> VaultScreen(
                        controller = vaultController,
                        onOpenLocalFile = onOpenLocalFile,
                        cloudThumbnailSource = session.cloudThumbnailSource,
                        loadCloudThumbnailsOnMobileData = loadCloudThumbnailsOnMobileData,
                        hasMediaPermission = hasMediaPermission,
                        onRequestMediaPermissionAndScan = onRequestMediaPermissionAndScan,
                        canPickFolderToMatch = !hasAllFilesAccess,
                        savedReconciliationFolderCount = savedReconciliationFolderCount,
                        isScanBannerDismissed = isScanBannerDismissed,
                        onDismissScanBanner = onDismissScanBanner,
                        onPickFolderToMatch = {
                            onBeforeExternalLaunch()
                            reconciliationFolderLauncher.launch(null)
                        },
                        onOpenPhotoViewer = { photos, initialId ->
                            activePhotoViewer = photos to initialId
                        },
                        onOpenVideoPlayer = { file ->
                            activeVideoPlayer = file
                        },
                        onOpenAudioPlayer = { file ->
                            activeAudioPlayer = file
                        },
                        onOpenPdfViewer = { file ->
                            activePdfViewer = file
                        },
                        onOpenMarkdownViewer = { file ->
                            activeMarkdownViewer = file
                        },
                        onOpenTextViewer = { file ->
                            activeTextViewer = file
                        },
                        onOpenWithExternalApp = { file ->
                            requestExternalOpen(file, null)
                        },
                        onShowSnackbar = showSnackbar,
                        onShowUndoSnackbar = showUndoSnackbar
                    )
                    2 -> BackupRulesScreen(
                        controller = rulesController,
                        onPickSafFolder = {
                            onBeforeExternalLaunch()
                            safTreeLauncher.launch(null)
                        },
                        onAddRootDownloadsRule = { onAddRootDownloadsRule(rulesController, scope) },
                        onShowSnackbar = showSnackbar
                    )
                    3 -> SettingsScreen(
                        controller = settingsController,
                        notificationsEnabled = notificationsEnabled,
                        onConfigureNotifications = onConfigureNotifications,
                        onRequestBiometricToggle = { requested ->
                            onRequestBiometricToggle(requested, settingsController, scope)
                        },
                        blockViewerScreenshots = blockViewerScreenshots,
                        onToggleBlockViewerScreenshots = onToggleBlockViewerScreenshots,
                        loadCloudThumbnailsOnMobileData = loadCloudThumbnailsOnMobileData,
                        onToggleCloudThumbnailsOnMobileData = onToggleCloudThumbnailsOnMobileData,
                        themeMode = themeMode,
                        onSelectThemeMode = onSelectThemeMode,
                        bucketPreset = session.bucketConfig.preset,
                        aboutInfo = aboutInfo,
                        localDeviceId = session.localDeviceId,
                        lastBackgroundCheckAtEpochMs = lastBackgroundCheckAtEpochMs,
                        onOpenAppBatterySettings = onOpenAppBatterySettings,
                        customDownloadFolderLabel = customDownloadTreeUri?.let { formatSafTreeDisplayName(it) },
                        onChooseCustomDownloadFolder = {
                            onBeforeExternalLaunch()
                            customDownloadFolderLauncher.launch(null)
                        },
                        onResetCustomDownloadFolder = { onResetCustomDownloadFolder(scope) },
                        savedReconciliationFolderCount = savedReconciliationFolderCount,
                        onScanDeviceForMatches = {
                            if (!hasMediaPermission) {
                                onRequestMediaPermissionAndScan()
                            } else {
                                scope.launch { settingsController.scanDeviceForLocalMatches() }
                            }
                        },
                        onPickFolderToMatch = {
                            onBeforeExternalLaunch()
                            settingsReconciliationFolderLauncher.launch(null)
                        },
                        onOpenUrl = onOpenUrl,
                        onRateOnPlay = onRateOnPlay,
                        onShowSnackbar = showSnackbar
                    )
                }
            }
        }

        activePhotoViewer?.let { (photos, initialId) ->
            PhotoViewerOverlay(
                photos = photos,
                initialFileId = initialId,
                allFolders = allFolders,
                previewSource = session.previewSource,
                flagSecureEnabled = blockViewerScreenshots,
                restoreLightSystemBars = !useDarkTheme,
                onClose = { activePhotoViewer = null },
                onDownloadFile = { file ->
                    scope.launch { vaultController.downloadFile(file.fileId) }
                },
                onMoveFileToFolder = { fileId, destination ->
                    scope.launch {
                        vaultController.moveFilesWithUndo(
                            fileIds = listOf(fileId),
                            targetFolderId = destination.folderId,
                            targetFolderName = destination.name
                        )
                    }
                },
                onCreateFolder = { parentId, name ->
                    vaultController.createFolderInParent(parentId, name)
                },
                onDeleteFile = { file ->
                    scope.launch { vaultController.deleteFile(file.fileId) }
                    val remaining = photos.filterNot { it.fileId == file.fileId }
                    activePhotoViewer = if (remaining.isEmpty()) {
                        null
                    } else {
                        remaining to remaining.first().fileId
                    }
                }
            )
        }

        activeVideoPlayer?.let { videoFile ->
            VideoPlayerOverlay(
                file = videoFile,
                allFolders = allFolders,
                previewSource = session.previewSource,
                flagSecureEnabled = blockViewerScreenshots,
                restoreLightSystemBars = !useDarkTheme,
                onClose = { activeVideoPlayer = null },
                onDownloadFile = { file ->
                    scope.launch { vaultController.downloadFile(file.fileId) }
                },
                onMoveFileToFolder = { fileId, destination ->
                    scope.launch {
                        vaultController.moveFilesWithUndo(
                            fileIds = listOf(fileId),
                            targetFolderId = destination.folderId,
                            targetFolderName = destination.name
                        )
                    }
                },
                onCreateFolder = { parentId, name ->
                    vaultController.createFolderInParent(parentId, name)
                }
            )
        }

        activeAudioPlayer?.let { audioFile ->
            AudioPlayerOverlay(
                file = audioFile,
                allFolders = allFolders,
                previewSource = session.previewSource,
                flagSecureEnabled = blockViewerScreenshots,
                restoreLightSystemBars = !useDarkTheme,
                onClose = { activeAudioPlayer = null },
                onDownloadFile = { file ->
                    scope.launch { vaultController.downloadFile(file.fileId) }
                },
                onMoveFileToFolder = { fileId, destination ->
                    scope.launch {
                        vaultController.moveFilesWithUndo(
                            fileIds = listOf(fileId),
                            targetFolderId = destination.folderId,
                            targetFolderName = destination.name
                        )
                    }
                },
                onCreateFolder = { parentId, name ->
                    vaultController.createFolderInParent(parentId, name)
                },
                onDeleteFile = { file ->
                    scope.launch { vaultController.deleteFile(file.fileId) }
                }
            )
        }

        activePdfViewer?.let { pdfFile ->
            PdfViewerOverlay(
                file = pdfFile,
                allFolders = allFolders,
                previewSource = session.previewSource,
                flagSecureEnabled = blockViewerScreenshots,
                darkTheme = useDarkTheme,
                restoreLightSystemBars = !useDarkTheme,
                onClose = { activePdfViewer = null },
                onOpenWithExternalApp = { file, readyUri ->
                    requestExternalOpen(file, readyUri)
                },
                onDownloadFile = { file ->
                    scope.launch { vaultController.downloadFile(file.fileId) }
                },
                onMoveFileToFolder = { fileId, destination ->
                    scope.launch {
                        vaultController.moveFilesWithUndo(
                            fileIds = listOf(fileId),
                            targetFolderId = destination.folderId,
                            targetFolderName = destination.name
                        )
                    }
                },
                onCreateFolder = { parentId, name ->
                    vaultController.createFolderInParent(parentId, name)
                },
                onDeleteFile = { file ->
                    scope.launch { vaultController.deleteFile(file.fileId) }
                }
            )
        }

        activeMarkdownViewer?.let { mdFile ->
            MarkdownViewerOverlay(
                file = mdFile,
                allFolders = allFolders,
                previewSource = session.previewSource,
                flagSecureEnabled = blockViewerScreenshots,
                darkTheme = useDarkTheme,
                restoreLightSystemBars = !useDarkTheme,
                onClose = { activeMarkdownViewer = null },
                onOpenUrl = onOpenUrl,
                onOpenWithExternalApp = { file, readyUri ->
                    requestExternalOpen(file, readyUri)
                },
                onDownloadFile = { file ->
                    scope.launch { vaultController.downloadFile(file.fileId) }
                },
                onMoveFileToFolder = { fileId, destination ->
                    scope.launch {
                        vaultController.moveFilesWithUndo(
                            fileIds = listOf(fileId),
                            targetFolderId = destination.folderId,
                            targetFolderName = destination.name
                        )
                    }
                },
                onCreateFolder = { parentId, name ->
                    vaultController.createFolderInParent(parentId, name)
                },
                onDeleteFile = { file ->
                    scope.launch { vaultController.deleteFile(file.fileId) }
                }
            )
        }

        activeTextViewer?.let { textFile ->
            TextViewerOverlay(
                file = textFile,
                allFolders = allFolders,
                previewSource = session.previewSource,
                flagSecureEnabled = blockViewerScreenshots,
                darkTheme = useDarkTheme,
                restoreLightSystemBars = !useDarkTheme,
                onClose = { activeTextViewer = null },
                onOpenWithExternalApp = { file, readyUri ->
                    requestExternalOpen(file, readyUri)
                },
                onDownloadFile = { file ->
                    scope.launch { vaultController.downloadFile(file.fileId) }
                },
                onMoveFileToFolder = { fileId, destination ->
                    scope.launch {
                        vaultController.moveFilesWithUndo(
                            fileIds = listOf(fileId),
                            targetFolderId = destination.folderId,
                            targetFolderName = destination.name
                        )
                    }
                },
                onCreateFolder = { parentId, name ->
                    vaultController.createFolderInParent(parentId, name)
                },
                onDeleteFile = { file ->
                    scope.launch { vaultController.deleteFile(file.fileId) }
                }
            )
        }

        pendingExternalOpenFile?.let { file ->
            val loading = pendingExternalOpenState as? PreviewLoadState.Loading
            AlertDialog(
                onDismissRequest = {
                    pendingExternalOpenJob?.cancel()
                    session.previewSource.clearPreview(file.fileId)
                    pendingExternalOpenFile = null
                    pendingExternalOpenState = PreviewLoadState.Idle
                },
                title = { Text("Decrypting file…") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(file.displayName, style = MaterialTheme.typography.bodyMedium)
                        val progress = if (loading != null && loading.totalBytes > 0L) {
                            (loading.bytesDecrypted.toFloat() / loading.totalBytes.toFloat()).coerceIn(0f, 1f)
                        } else {
                            null
                        }
                        if (progress != null) {
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = {
                        pendingExternalOpenJob?.cancel()
                        session.previewSource.clearPreview(file.fileId)
                        pendingExternalOpenFile = null
                        pendingExternalOpenState = PreviewLoadState.Idle
                    }) {
                        Text("Cancel")
                    }
                }
            )
        }
    }
}

@Composable
private fun VaultLockedScreen(
    bucketSummary: String,
    canUnlockWithBiometric: Boolean,
    onTriggerBiometricUnlock: () -> Unit,
    onUseSavedPassphrase: suspend () -> String?,
    onUnlockWithPassphrase: suspend (String) -> CipherSiloResult<Unit>,
    onUnlockWithRecoveryKey: suspend (List<String>) -> CipherSiloResult<Unit>,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    val inputBringIntoView = remember { BringIntoViewRequester() }
    var useRecoveryMode by rememberSaveable { mutableStateOf(false) }
    var passphrase by remember { mutableStateOf("") }
    var showPassphrase by rememberSaveable { mutableStateOf(false) }
    var recoveryInput by remember { mutableStateOf("") }
    var isLoading by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val triggerUnlock: () -> Unit = {
        if (!isLoading && (if (!useRecoveryMode) passphrase.isNotEmpty() else recoveryInput.isNotBlank())) {
            isLoading = true
            errorMessage = null
            scope.launch {
                val result = if (!useRecoveryMode) {
                    val current = passphrase
                    passphrase = ""
                    onUnlockWithPassphrase(current)
                } else {
                    val words = recoveryInput.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                    recoveryInput = ""
                    onUnlockWithRecoveryKey(words)
                }
                isLoading = false
                if (result is CipherSiloResult.Failure) {
                    errorMessage = result.error.message
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .then(modifier)
            .imePadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Spacer(Modifier.height(16.dp))
            Box(
                modifier = Modifier
                    .size(60.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(30.dp)
                )
            }
            Text("Vault Locked", style = MaterialTheme.typography.headlineMedium)
            Text(
                text = bucketSummary,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            errorMessage?.let { msg ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Text(
                        text = msg,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            if (canUnlockWithBiometric) {
                Button(
                    onClick = onTriggerBiometricUnlock,
                    enabled = !isLoading,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Rounded.Fingerprint, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.size(8.dp))
                    Text("Unlock with Biometrics")
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !useRecoveryMode,
                    onClick = {
                        useRecoveryMode = false
                        errorMessage = null
                    },
                    label = { Text("Passphrase") }
                )
                FilterChip(
                    selected = useRecoveryMode,
                    onClick = {
                        useRecoveryMode = true
                        errorMessage = null
                    },
                    label = { Text("24-Word Recovery Key") }
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .bringIntoViewRequester(inputBringIntoView),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (!useRecoveryMode) {
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = {
                            passphrase = it
                            errorMessage = null
                        },
                        label = { Text("Vault Passphrase") },
                        visualTransformation = if (showPassphrase) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { showPassphrase = !showPassphrase }) {
                                Icon(
                                    imageVector = if (showPassphrase) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (showPassphrase) "Hide passphrase" else "Show passphrase"
                                )
                            }
                        },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(onDone = { triggerUnlock() }),
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { contentType = ContentType.Password }
                            .onFocusEvent { state ->
                                if (state.isFocused) {
                                    scope.launch { inputBringIntoView.bringIntoView() }
                                }
                            }
                    )
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val saved = onUseSavedPassphrase()
                                if (saved == null) {
                                    errorMessage = "No saved CipherSilo passphrase found on this device."
                                } else {
                                    passphrase = saved
                                    errorMessage = null
                                }
                            }
                        },
                        enabled = !isLoading,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Use Saved Passphrase")
                    }
                } else {
                    OutlinedTextField(
                        value = recoveryInput,
                        onValueChange = {
                            recoveryInput = it
                            errorMessage = null
                        },
                        label = { Text("24 BIP39 Recovery Words") },
                        minLines = 3,
                        modifier = Modifier
                            .fillMaxWidth()
                            .onFocusEvent { state ->
                                if (state.isFocused) {
                                    scope.launch { inputBringIntoView.bringIntoView() }
                                }
                            }
                    )
                }

                Button(
                    onClick = triggerUnlock,
                    enabled = !isLoading && (if (!useRecoveryMode) passphrase.isNotEmpty() else recoveryInput.isNotBlank()),
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    } else {
                        Text("Unlock Vault")
                    }
                }
            }
        }
    }
}
