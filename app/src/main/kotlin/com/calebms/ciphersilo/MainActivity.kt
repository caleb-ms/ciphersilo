package com.calebms.ciphersilo

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.core.model.BackupSourceType
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.sync.VaultBootstrapper
import com.calebms.ciphersilo.feature.dashboard.DashboardController
import com.calebms.ciphersilo.feature.dashboard.DashboardScreen
import com.calebms.ciphersilo.feature.onboarding.AndroidCredentialManagerBridge
import com.calebms.ciphersilo.feature.onboarding.OnboardingController
import com.calebms.ciphersilo.feature.onboarding.OnboardingFlow
import com.calebms.ciphersilo.feature.rules.BackupRulesScreen
import com.calebms.ciphersilo.feature.rules.RulesController
import com.calebms.ciphersilo.feature.rules.SettingsController
import com.calebms.ciphersilo.feature.rules.SettingsScreen
import com.calebms.ciphersilo.feature.vault.VaultBrowserController
import com.calebms.ciphersilo.feature.vault.VaultScreen
import com.calebms.ciphersilo.ui.theme.CipherSiloTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var container: AppContainer
    private val notificationsEnabledFlow = MutableStateFlow(false)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshNotificationStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        container = (application as CipherSiloApplication).container
        refreshNotificationStatus()

        setContent {
            CipherSiloTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val session by container.sessionState.collectAsState()
                    val notificationsEnabled by notificationsEnabledFlow.collectAsState()
                    val permissionLauncher = rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.RequestMultiplePermissions()
                    ) {
                        refreshNotificationStatus()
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
                                    credentialBridge = AndroidCredentialManagerBridge(this@MainActivity)
                                )
                            }
                            OnboardingFlow(
                                controller = onboardingController,
                                onOpenUrl = { url -> openExternalUrl(url) },
                                onFinished = { enableAutoBackup ->
                                    requestMediaPermissions()
                                    container.completeOnboarding(triggerInitialSync = enableAutoBackup)
                                }
                            )
                        }

                        is SessionState.Locked -> {
                            VaultLockedScreen(
                                bucketSummary = "${current.bucketConfig.preset.displayName} • ${current.bucketConfig.bucketName} (${current.bucketConfig.region})",
                                onUseSavedPassphrase = {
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
                                }
                            )
                        }

                        is SessionState.Unlocked -> {
                            UnlockedAppShell(
                                session = current,
                                notificationsEnabled = notificationsEnabled,
                                onConfigureNotifications = { handleConfigureNotifications() },
                                onTakePersistableReadPermission = { uri ->
                                    runCatching {
                                        contentResolver.takePersistableUriPermission(
                                            uri,
                                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                                        )
                                    }
                                },
                                onOpenLocalFile = { uriString -> openLocalFile(uriString) },
                                onAddRootDownloadsRule = { rulesController, scope ->
                                    handleAddRootDownloadsRule(rulesController, scope)
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshNotificationStatus()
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

    private fun handleConfigureNotifications() {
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
        openAppNotificationSettings()
    }

    private fun openAppNotificationSettings() {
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
                    .onFailure {
                        Toast.makeText(this, "Unable to open notification settings.", Toast.LENGTH_SHORT).show()
                    }
            }
    }

    private fun openExternalUrl(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        runCatching { startActivity(intent) }
            .onFailure {
                Toast.makeText(this, "No browser available to open link.", Toast.LENGTH_SHORT).show()
            }
    }

    private fun openLocalFile(uriString: String) {
        val uri = Uri.parse(uriString)
        val mimeType = runCatching { contentResolver.getType(uri) }.getOrNull() ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(intent) }
            .onFailure {
                Toast.makeText(this, "Unable to open local file.", Toast.LENGTH_SHORT).show()
            }
    }

    private fun handleAddRootDownloadsRule(
        rulesController: RulesController,
        scope: kotlinx.coroutines.CoroutineScope
    ) {
        if (!BuildConfig.ALLOW_ALL_FILES_ACCESS) {
            Toast.makeText(
                this,
                "Direct filesystem access is only available in the FOSS build.",
                Toast.LENGTH_SHORT
            ).show()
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
                }
            Toast.makeText(
                this,
                "Grant All Files Access, then tap again to add Downloads.",
                Toast.LENGTH_LONG
            ).show()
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
}

@Composable
private fun UnlockedAppShell(
    session: SessionState.Unlocked,
    notificationsEnabled: Boolean,
    onConfigureNotifications: () -> Unit,
    onTakePersistableReadPermission: (Uri) -> Unit,
    onOpenLocalFile: (String) -> Unit,
    onAddRootDownloadsRule: (RulesController, kotlinx.coroutines.CoroutineScope) -> Unit
) {
    val scope = rememberCoroutineScope()
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }

    val dashboardController = remember(session) { DashboardController(session.repository) }
    val vaultController = remember(session) { VaultBrowserController(session.repository) }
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

    val tabs = listOf("Dashboard", "Vault", "Rules", "Settings")

    Scaffold(
        bottomBar = {
            NavigationBar {
                tabs.forEachIndexed { index, label ->
                    NavigationBarItem(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        icon = { Text(label.take(1), fontWeight = FontWeight.Bold) },
                        label = { Text(label) }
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
                    onRequestManualFilePicker = { manualFilesLauncher.launch(arrayOf("*/*")) }
                )
                1 -> VaultScreen(
                    controller = vaultController,
                    onOpenLocalFile = onOpenLocalFile
                )
                2 -> BackupRulesScreen(
                    controller = rulesController,
                    onPickSafFolder = { safTreeLauncher.launch(null) },
                    onAddRootDownloadsRule = { onAddRootDownloadsRule(rulesController, scope) }
                )
                3 -> SettingsScreen(
                    controller = settingsController,
                    notificationsEnabled = notificationsEnabled,
                    onConfigureNotifications = onConfigureNotifications
                )
            }
        }
    }
}

@Composable
private fun VaultLockedScreen(
    bucketSummary: String,
    onUseSavedPassphrase: suspend () -> String?,
    onUnlockWithPassphrase: suspend (String) -> CipherSiloResult<Unit>,
    onUnlockWithRecoveryKey: suspend (List<String>) -> CipherSiloResult<Unit>
) {
    val scope = rememberCoroutineScope()
    var useRecoveryMode by rememberSaveable { mutableStateOf(false) }
    var passphrase by remember { mutableStateOf("") }
    var recoveryInput by remember { mutableStateOf("") }
    var isLoading by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "Vault Locked",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = bucketSummary,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.secondary
        )

        errorMessage?.let { msg ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = msg,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(12.dp)
                )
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

        if (!useRecoveryMode) {
            OutlinedTextField(
                value = passphrase,
                onValueChange = {
                    passphrase = it
                    errorMessage = null
                },
                label = { Text("Vault Passphrase") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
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
                modifier = Modifier.fillMaxWidth()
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
                modifier = Modifier.fillMaxWidth()
            )
        }

        Button(
            onClick = {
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
            },
            enabled = !isLoading && (if (!useRecoveryMode) passphrase.isNotEmpty() else recoveryInput.isNotBlank()),
            modifier = Modifier.fillMaxWidth()
        ) {
            if (isLoading) {
                CircularProgressIndicator(modifier = Modifier.padding(end = 8.dp))
            }
            Text("Unlock Vault")
        }
    }
}
