package com.calebms.ciphersilo.feature.rules

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Password
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PrivacyTip
import androidx.compose.material.icons.rounded.RateReview
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.ScreenshotMonitor
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.SignalCellularAlt
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.ProviderPreset
import com.calebms.ciphersilo.core.model.SyncPreferences
import com.calebms.ciphersilo.core.model.ThemeMode
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

data class AppAboutInfo(
    val versionName: String,
    val versionCode: Int,
    val flavorLabel: String,
    val isPlayFlavor: Boolean
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    controller: SettingsController,
    notificationsEnabled: Boolean = true,
    onConfigureNotifications: () -> Unit = {},
    onRequestBiometricToggle: ((Boolean) -> Unit)? = null,
    blockViewerScreenshots: Boolean = false,
    onToggleBlockViewerScreenshots: (Boolean) -> Unit = {},
    loadCloudThumbnailsOnMobileData: Boolean = false,
    onToggleCloudThumbnailsOnMobileData: (Boolean) -> Unit = {},
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    onSelectThemeMode: (ThemeMode) -> Unit = {},
    bucketPreset: ProviderPreset = ProviderPreset.CUSTOM_S3,
    aboutInfo: AppAboutInfo = AppAboutInfo("0.1.0", 1, "FOSS", false),
    localDeviceId: String = "",
    lastBackgroundCheckAtEpochMs: Long? = null,
    onOpenAppBatterySettings: () -> Unit = {},
    customDownloadFolderLabel: String? = null,
    onChooseCustomDownloadFolder: () -> Unit = {},
    onResetCustomDownloadFolder: () -> Unit = {},
    savedReconciliationFolderCount: Int = 0,
    onScanDeviceForMatches: () -> Unit = {},
    onPickFolderToMatch: () -> Unit = {},
    onOpenUrl: (String) -> Unit = {},
    onRateOnPlay: () -> Unit = {},
    onShowSnackbar: (String) -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val prefs by controller.preferences.collectAsState(initial = SyncPreferences())
    val devices by controller.connectedDevices.collectAsState(initial = emptyList())
    val isRefreshingDevices by controller.isRefreshingDevices.collectAsState()
    val isScanningDevice by controller.isScanningDevice.collectAsState()
    val status by controller.statusMessage.collectAsState()
    val report by controller.exportedReport.collectAsState()
    val backfillProgress by controller.backfillProgressText.collectAsState()

    var showRotateDialog by remember { mutableStateOf(false) }
    var showDisconnectDialog by remember { mutableStateOf(false) }
    var showCreditsDialog by remember { mutableStateOf(false) }
    var selectedDevice by remember { mutableStateOf<DeviceProfile?>(null) }
    var devicePendingRemoval by remember { mutableStateOf<DeviceProfile?>(null) }
    var showAllDevices by remember { mutableStateOf(false) }
    var showCompromisedHelp by remember { mutableStateOf(false) }
    val sortedDevices = remember(devices, localDeviceId) {
        sortConnectedDevices(devices, localDeviceId)
    }
    var backfillJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var newPass by remember { mutableStateOf("") }
    var confirmPass by remember { mutableStateOf("") }
    var showNewPass by remember { mutableStateOf(false) }
    var showConfirmPass by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        controller.refreshConnectedDevices(silent = true)
    }

    LaunchedEffect(status) {
        status?.let { msg ->
            onShowSnackbar(msg)
            controller.dismissStatus()
        }
    }

    selectedDevice?.let { device ->
        ModalBottomSheet(
            onDismissRequest = { selectedDevice = null },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        Icons.Rounded.Devices,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        text = device.friendlyName,
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f)
                    )
                    if (localDeviceId.isNotBlank() && device.deviceId == localDeviceId) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Text(
                                text = "This device",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                DeviceDetailRow("Platform & Version", "${device.platform} v${device.appVersion}")
                DeviceDetailRow("Device ID", "ID: ${formatShortDeviceId(device.deviceId)}")
                DeviceDetailRow(
                    "First connected",
                    if (device.firstConnectedAtEpochMs > 0L) {
                        formatDeviceTimestamp(device.firstConnectedAtEpochMs)
                    } else {
                        "Not recorded (v1.0.0)"
                    }
                )
                DeviceDetailRow("Last activity", formatDeviceTimestamp(device.lastSyncEpochMs))
                Spacer(Modifier.height(4.dp))
                val isCurrentDevice = localDeviceId.isNotBlank() && device.deviceId == localDeviceId
                if (!isCurrentDevice) {
                    OutlinedButton(
                        onClick = { devicePendingRemoval = device },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) {
                        Text("Remove from list")
                    }
                }
                OutlinedButton(
                    onClick = { selectedDevice = null },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Close")
                }
            }
        }
    }

    devicePendingRemoval?.let { target ->
        val shortId = formatShortDeviceId(target.deviceId)
        AlertDialog(
            onDismissRequest = { devicePendingRemoval = null },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("Remove device from list?") },
            text = {
                Text(
                    "Remove ${target.friendlyName} (ID: $shortId) from Connected Devices? " +
                        "This removes the entry from the list only. To block access to your bucket, " +
                        "revoke its API key in your storage provider dashboard."
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    onClick = {
                        devicePendingRemoval = null
                        scope.launch {
                            val removed = controller.removeConnectedDevice(target)
                            if (removed && selectedDevice?.deviceId == target.deviceId) {
                                selectedDevice = null
                            }
                        }
                    }
                ) {
                    Text("Remove")
                }
            },
            dismissButton = {
                TextButton(onClick = { devicePendingRemoval = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showRotateDialog) {
        AlertDialog(
            onDismissRequest = { showRotateDialog = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("Change Vault Passphrase") },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .imePadding()
                ) {
                    Text(
                        "Only re-wraps your Master Key in vault.json — zero blobs are re-uploaded.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = newPass,
                        onValueChange = { newPass = it },
                        label = { Text("New Passphrase") },
                        visualTransformation = if (showNewPass) {
                            androidx.compose.ui.text.input.VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { showNewPass = !showNewPass }) {
                                Icon(
                                    imageVector = if (showNewPass) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (showNewPass) "Hide passphrase" else "Show passphrase"
                                )
                            }
                        },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Password,
                            autoCorrectEnabled = false,
                            imeAction = androidx.compose.ui.text.input.ImeAction.Next
                        ),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = confirmPass,
                        onValueChange = { confirmPass = it },
                        label = { Text("Confirm Passphrase") },
                        visualTransformation = if (showConfirmPass) {
                            androidx.compose.ui.text.input.VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { showConfirmPass = !showConfirmPass }) {
                                Icon(
                                    imageVector = if (showConfirmPass) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (showConfirmPass) "Hide passphrase" else "Show passphrase"
                                )
                            }
                        },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Password,
                            autoCorrectEnabled = false,
                            imeAction = androidx.compose.ui.text.input.ImeAction.Done
                        ),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val p = newPass
                    val c = confirmPass
                    newPass = ""
                    confirmPass = ""
                    showRotateDialog = false
                    scope.launch { controller.changePassphrase(p, c) }
                }) { Text("Update") }
            },
            dismissButton = {
                TextButton(onClick = { showRotateDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showCreditsDialog) {
        AlertDialog(
            onDismissRequest = { showCreditsDialog = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("License & Credits") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        "MIT License",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        "CipherSilo is open-source software licensed under the MIT License. " +
                            "Zero developer servers, zero analytics, full user ownership of encryption keys and storage.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text("Open-Source Libraries", style = MaterialTheme.typography.titleSmall)
                    listOf(
                        "Libsodium / Lazysodium Android — XChaCha20-Poly1305 & Argon2id",
                        "Apache Commons Codec — BLAKE3 streaming digest",
                        "Square OkHttp — S3 HTTP transport",
                        "Jetpack Compose & Material 3 — UI toolkit",
                        "AndroidX Room — Local SQLite vault index",
                        "AndroidX WorkManager — Background sync scheduling",
                        "AndroidX Biometric & Fragment — Unlock Gate",
                        "AndroidX Credentials — Vault passphrase manager integration",
                        "Coil — Local image & video frame thumbnails",
                        "AndroidX Media3 ExoPlayer — In-app video playback",
                        "Kotlin Coroutines & Serialization — Async & JSON wire format",
                        "BIP39 English Wordlist — 24-word recovery mnemonic"
                    ).forEach { lib ->
                        Text("• $lib", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showCreditsDialog = false }) { Text("Close") }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            "Settings",
            style = MaterialTheme.typography.headlineMedium,
            modifier = Modifier.padding(top = 4.dp)
        )

        // Appearance Card
        SettingsSectionCard(title = "Appearance") {
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                ThemeMode.entries.forEachIndexed { index, mode ->
                    SegmentedButton(
                        selected = themeMode == mode,
                        onClick = { onSelectThemeMode(mode) },
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = ThemeMode.entries.size
                        ),
                        label = { Text(mode.label) }
                    )
                }
            }
        }

        // Notifications Card
        SettingsSectionCard(title = "Notifications") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(Icons.Rounded.Notifications, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text("Backup notifications", style = MaterialTheme.typography.bodyMedium)
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (notificationsEnabled) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.errorContainer
                    }
                ) {
                    Text(
                        text = if (notificationsEnabled) "Enabled" else "Disabled",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (notificationsEnabled) {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onErrorContainer
                        },
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                    )
                }
            }
            Text(
                text = "Active Transfers (progress in shade) and Backup & Download Alerts. Tap Manage Notification Settings → Active Transfers to customize sound or visibility.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = onConfigureNotifications,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(if (notificationsEnabled) "Manage Notification Settings" else "Enable Notifications")
            }
        }

        // Sync Schedule Card
        SettingsSectionCard(title = "Sync Schedule") {
            SyncFrequencyOption.entries.forEach { option ->
                val selected = prefs.periodicIntervalMinutes == option.intervalMinutes
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            scope.launch { controller.updateSyncFrequency(option.intervalMinutes) }
                        }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = selected,
                        onClick = { scope.launch { controller.updateSyncFrequency(option.intervalMinutes) } }
                    )
                    Column(modifier = Modifier.padding(start = 6.dp)) {
                        Text(option.label, style = MaterialTheme.typography.bodyMedium)
                        option.note?.let { note ->
                            Text(
                                text = note,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Last background check: ${formatRelativeTime(lastBackgroundCheckAtEpochMs)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "Next scheduled: ${formatNextScheduledEstimate(prefs.periodicIntervalMinutes, lastBackgroundCheckAtEpochMs)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onOpenAppBatterySettings)
                    .padding(vertical = 6.dp, horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(Icons.Rounded.Schedule, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Column(modifier = Modifier.weight(1f)) {
                    Text("Delayed backups?", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Set battery usage to Unrestricted on OnePlus / Samsung / Xiaomi",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    imageVector = Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(Icons.Rounded.SignalCellularAlt, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Column(modifier = Modifier.weight(1f)) {
                    Text("Load cloud thumbnails on mobile data", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Off by default to save cellular bandwidth",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = loadCloudThumbnailsOnMobileData,
                    onCheckedChange = onToggleCloudThumbnailsOnMobileData
                )
            }
        }

        // Downloads Card
        SettingsSectionCard(title = "Downloads") {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    Icons.Rounded.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Download Location", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = customDownloadFolderLabel ?: "CipherSilo folders (Default)",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = if (customDownloadFolderLabel == null) {
                            "Photos → Pictures/CipherSilo, Videos → Movies/CipherSilo, Files → Downloads/CipherSilo"
                        } else {
                            "All downloaded files are saved to this folder."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (customDownloadFolderLabel == null) {
                OutlinedButton(
                    onClick = onChooseCustomDownloadFolder,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Choose folder")
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = onChooseCustomDownloadFolder,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Change")
                    }
                    TextButton(onClick = onResetCustomDownloadFolder) {
                        Text("Reset to default")
                    }
                }
            }
            Text(
                text = "Android requires selecting a subfolder (not the top-level Downloads folder). Photos/videos saved outside Pictures or Movies may not appear in Gallery.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // Security Card
        SettingsSectionCard(title = "Security") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(Icons.Rounded.Fingerprint, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Column(modifier = Modifier.weight(1f)) {
                    Text("Biometric App Lock", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Require fingerprint or screen lock on resume",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = prefs.biometricLockEnabled,
                    onCheckedChange = { enabled ->
                        if (onRequestBiometricToggle != null) {
                            onRequestBiometricToggle(enabled)
                        } else {
                            scope.launch { controller.toggleBiometricLock(enabled) }
                        }
                    }
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(Icons.Rounded.ScreenshotMonitor, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Column(modifier = Modifier.weight(1f)) {
                    Text("Block screenshots in media viewer", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Prevents screenshots and screen recording while viewing decrypted photos or videos",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = blockViewerScreenshots,
                    onCheckedChange = onToggleBlockViewerScreenshots
                )
            }
            OutlinedButton(
                onClick = { showRotateDialog = true },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Rounded.Password, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Change Vault Passphrase")
            }
            Button(
                onClick = { scope.launch { controller.lockNow() } },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Rounded.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Lock Now")
            }
        }

        // Storage Provider Card (redacted — zero secrets)
        SettingsSectionCard(title = "Storage Provider") {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                SettingsProviderBadge(bucketPreset)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(bucketPreset.displayName, style = MaterialTheme.typography.titleSmall)
                    Text(
                        controller.bucketSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            OutlinedButton(
                onClick = { showDisconnectDialog = true },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f))
            ) {
                Text("Disconnect Bucket")
            }
        }

        if (showDisconnectDialog) {
            AlertDialog(
                onDismissRequest = { showDisconnectDialog = false },
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                title = { Text("Disconnect ${bucketPreset.displayName}?") },
                text = {
                    Text(
                        if (bucketPreset == ProviderPreset.GOOGLE_DRIVE) {
                            "This revokes and clears your local Google Drive OAuth tokens and local index on this device. Your encrypted cloud vault in app data is NOT deleted."
                        } else {
                            "This clears your saved credentials and local index on this device. Your encrypted cloud backup is NOT deleted."
                        }
                    )
                },
                confirmButton = {
                    Button(
                        onClick = {
                            showDisconnectDialog = false
                            scope.launch { controller.disconnectBucket() }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    ) {
                        Text("Disconnect")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showDisconnectDialog = false }) {
                        Text("Cancel")
                    }
                }
            )
        }

        // Connected Devices Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Connected Devices (${devices.size})",
                        style = MaterialTheme.typography.titleMedium
                    )
                    IconButton(
                        onClick = { scope.launch { controller.refreshConnectedDevices(silent = false) } },
                        enabled = !isRefreshingDevices,
                        modifier = Modifier.size(32.dp)
                    ) {
                        if (isRefreshingDevices) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Refresh connected devices",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
                if (sortedDevices.isEmpty()) {
                    Text(
                        "No device profiles synced yet. Tap refresh to check your bucket.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    val visibleDevices = if (!showAllDevices && sortedDevices.size > 3) {
                        sortedDevices.take(3)
                    } else {
                        sortedDevices
                    }
                    visibleDevices.forEach { d ->
                        val isCurrentDevice = localDeviceId.isNotBlank() && d.deviceId == localDeviceId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { selectedDevice = d }
                                .padding(vertical = 6.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                Icons.Rounded.Devices,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = d.friendlyName,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                    if (isCurrentDevice) {
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = MaterialTheme.colorScheme.primaryContainer
                                        ) {
                                            Text(
                                                text = "This device",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = "${d.platform} • v${d.appVersion} • ${formatCompactRelativeActivity(d.lastSyncEpochMs)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Icon(
                                imageVector = Icons.Rounded.ChevronRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    if (sortedDevices.size > 3) {
                        TextButton(
                            onClick = { showAllDevices = !showAllDevices },
                            modifier = Modifier.align(Alignment.Start)
                        ) {
                            Text(if (showAllDevices) "Show fewer" else "Show all (${sortedDevices.size})")
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { showCompromisedHelp = !showCompromisedHelp }
                        .padding(vertical = 4.dp, horizontal = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Security,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Think your bucket is compromised?",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        imageVector = if (showCompromisedHelp) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
                if (showCompromisedHelp) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "1. Revoke your API / application key in your storage provider dashboard (B2, R2, or S3), create a new bucket-scoped key, and reconnect CipherSilo. This is the only way to immediately stop external access to your bucket.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "2. Rotate your Vault Passphrase in Settings (use your 24-word Recovery Key if the passphrase itself was exposed).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // Diagnostics & Repair Card
        SettingsSectionCard(title = "Diagnostics & Repair") {
            OutlinedButton(
                onClick = onScanDeviceForMatches,
                enabled = !isScanningDevice,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                if (isScanningDevice) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Rounded.PhoneAndroid, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(8.dp))
                Text(if (isScanningDevice) "Scanning device…" else "Scan device for matches")
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                OutlinedButton(
                    onClick = onPickFolderToMatch,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Rounded.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Pick folder to match files")
                }
                Text(
                    text = if (savedReconciliationFolderCount > 0) {
                        "Matched folders ($savedReconciliationFolderCount) — read-only, no uploads"
                    } else {
                        "Select a folder to match existing PDFs, docs, and audio locally (read-only)"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }
            OutlinedButton(
                onClick = { scope.launch { controller.rebuildLocalIndex() } },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Rebuild Local Index from Bucket")
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val activeProgress = backfillProgress
                OutlinedButton(
                    onClick = {
                        if (activeProgress != null) {
                            backfillJob?.cancel()
                            backfillJob = null
                        } else {
                            backfillJob = scope.launch { controller.generateMissingThumbnails() }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Rounded.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (activeProgress != null) "Cancel Thumbnail Generation" else "Generate missing thumbnails")
                }
                Text(
                    text = activeProgress ?: "Creates encrypted previews for already-backed-up local photos & videos",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }
            OutlinedButton(
                onClick = { controller.clearThumbnailCache() },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Clear thumbnail cache")
            }
            OutlinedButton(
                onClick = { scope.launch { controller.generateRedactedUsageReport() } },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Rounded.Build, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Export Redacted Usage Report")
            }
            report?.let { text ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        }

        // About CipherSilo Card
        SettingsSectionCard(title = "About CipherSilo") {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(bottom = 4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_ciphersilo_emblem),
                        contentDescription = "CipherSilo logo",
                        modifier = Modifier.size(38.dp)
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("CipherSilo", style = MaterialTheme.typography.titleMedium)
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHighest
                        ) {
                            Text(
                                "v${aboutInfo.versionName}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Text(
                                aboutInfo.flavorLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        "Zero-knowledge encrypted bucket backup",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            AboutLinkRow(
                icon = Icons.Rounded.Code,
                title = "GitHub Repository",
                subtitle = "github.com/caleb-ms/ciphersilo",
                onClick = { onOpenUrl("https://github.com/caleb-ms/ciphersilo") }
            )
            AboutLinkRow(
                icon = Icons.Rounded.StarOutline,
                title = "Star on GitHub",
                subtitle = "Support open-source development",
                onClick = { onOpenUrl("https://github.com/caleb-ms/ciphersilo") }
            )
            if (aboutInfo.isPlayFlavor) {
                AboutLinkRow(
                    icon = Icons.Rounded.RateReview,
                    title = "Rate on Google Play",
                    subtitle = "Share feedback with other users",
                    onClick = onRateOnPlay
                )
            }
            AboutLinkRow(
                icon = Icons.Rounded.Language,
                title = "Website & Setup Guides",
                subtitle = "ciphersilo.calebms.com",
                onClick = { onOpenUrl("https://ciphersilo.calebms.com") }
            )
            AboutLinkRow(
                icon = Icons.Rounded.PrivacyTip,
                title = "Privacy Policy",
                subtitle = "ciphersilo.calebms.com/privacy",
                onClick = { onOpenUrl("https://ciphersilo.calebms.com/privacy") }
            )
            AboutLinkRow(
                icon = Icons.Rounded.BugReport,
                title = "Report an Issue",
                subtitle = "Open an issue on GitHub",
                onClick = { onOpenUrl("https://github.com/caleb-ms/ciphersilo/issues") }
            )
            AboutLinkRow(
                icon = Icons.Rounded.Person,
                title = "Developer",
                subtitle = "Caleb MS Group (@caleb-ms)",
                onClick = { onOpenUrl("https://github.com/caleb-ms") }
            )
            AboutLinkRow(
                icon = Icons.Rounded.Description,
                title = "License & Credits",
                subtitle = "MIT License & open-source libraries",
                onClick = { showCreditsDialog = true }
            )
        }

        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun AboutLinkRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
private fun DeviceDetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium
        )
    }
}

private fun formatDeviceTimestamp(epochMs: Long): String {
    if (epochMs <= 0L) return "Unknown"
    return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(epochMs))
}

private fun formatRelativeTime(epochMs: Long?): String {
    if (epochMs == null || epochMs <= 0L) return "Not yet"
    val diffMs = (System.currentTimeMillis() - epochMs).coerceAtLeast(0L)
    val minutes = diffMs / 60_000L
    val hours = minutes / 60L
    val days = hours / 24L
    return when {
        minutes < 1L -> "Just now"
        minutes < 60L -> "$minutes min ago"
        hours < 24L -> if (hours == 1L) "1 hr ago" else "$hours hrs ago"
        days == 1L -> "1 day ago"
        else -> "$days days ago"
    }
}

private fun formatNextScheduledEstimate(intervalMinutes: Long?, lastCheckEpochMs: Long?): String {
    if (intervalMinutes == null || intervalMinutes <= 0L) return "Manual only"
    if (lastCheckEpochMs == null || lastCheckEpochMs <= 0L) {
        return when (intervalMinutes) {
            60L -> "~1 hr after scheduling"
            360L -> "~6 hrs after scheduling"
            1440L -> "~24 hrs after scheduling"
            else -> "~$intervalMinutes min"
        }
    }
    val nextEpochMs = lastCheckEpochMs + intervalMinutes * 60_000L
    val remainingMs = nextEpochMs - System.currentTimeMillis()
    if (remainingMs <= 0L) return "Due soon (waiting for Android schedule & constraints)"
    val remMinutes = (remainingMs + 59_999L) / 60_000L
    val remHours = remMinutes / 60L
    return when {
        remMinutes < 60L -> "~$remMinutes min"
        remHours == 1L -> "~1 hr"
        else -> "~$remHours hrs"
    }
}

@Composable
private fun SettingsProviderBadge(preset: ProviderPreset) {
    val (drawableRes, tintBg) = when (preset) {
        ProviderPreset.CLOUDFLARE_R2 -> R.drawable.ic_provider_cloudflare_r2 to Color(0xFFF38020).copy(alpha = 0.14f)
        ProviderPreset.AWS_S3 -> R.drawable.ic_provider_aws_s3 to Color(0xFFFF9900).copy(alpha = 0.14f)
        ProviderPreset.BACKBLAZE_B2 -> R.drawable.ic_provider_backblaze_b2 to Color(0xFFE21E29).copy(alpha = 0.14f)
        ProviderPreset.GCS -> R.drawable.ic_provider_gcs to Color(0xFF4285F4).copy(alpha = 0.14f)
        ProviderPreset.WEBDAV -> R.drawable.ic_provider_webdav to Color(0xFF0082C9).copy(alpha = 0.14f)
        ProviderPreset.GOOGLE_DRIVE -> R.drawable.ic_provider_google_drive to Color(0xFF0F9D58).copy(alpha = 0.14f)
        ProviderPreset.CUSTOM_S3 -> R.drawable.ic_provider_custom_s3 to MaterialTheme.colorScheme.primaryContainer
    }
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(tintBg),
        contentAlignment = Alignment.Center
    ) {
        Image(
            painter = painterResource(drawableRes),
            contentDescription = preset.displayName,
            modifier = Modifier.size(26.dp)
        )
    }
}
