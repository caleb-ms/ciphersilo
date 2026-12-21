package com.calebms.ciphersilo.feature.rules

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.core.model.SyncPreferences
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(
    controller: SettingsController,
    notificationsEnabled: Boolean = true,
    onConfigureNotifications: () -> Unit = {},
    onRequestBiometricToggle: ((Boolean) -> Unit)? = null
) {
    val scope = rememberCoroutineScope()
    val prefs by controller.preferences.collectAsState(initial = SyncPreferences())
    val devices by controller.connectedDevices.collectAsState(initial = emptyList())
    val status by controller.statusMessage.collectAsState()
    val report by controller.exportedReport.collectAsState()

    var showRotateDialog by remember { mutableStateOf(false) }
    var newPass by remember { mutableStateOf("") }
    var confirmPass by remember { mutableStateOf("") }

    if (showRotateDialog) {
        AlertDialog(
            onDismissRequest = { showRotateDialog = false },
            title = { Text("Change Vault Passphrase") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Only re-wraps your Master Key in vault.json — zero blobs are re-uploaded.")
                    OutlinedTextField(
                        value = newPass,
                        onValueChange = { newPass = it },
                        label = { Text("New Passphrase") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = confirmPass,
                        onValueChange = { confirmPass = it },
                        label = { Text("Confirm Passphrase") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)

        status?.let { msg ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(msg, modifier = Modifier.weight(1f))
                    TextButton(onClick = { controller.dismissStatus() }) { Text("OK") }
                }
            }
        }

        // Notifications Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Notifications", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = if (notificationsEnabled) "Status: Enabled" else "Status: Disabled",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (notificationsEnabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    }
                )
                Text(
                    text = "Backup progress notifications show active encrypted uploads and failures.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = onConfigureNotifications,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (notificationsEnabled) "Manage Notification Settings" else "Enable Notifications")
                }
            }
        }

        // Sync Frequency Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Sync Frequency", style = MaterialTheme.typography.titleMedium)
                SyncFrequencyOption.entries.forEach { option ->
                    val selected = prefs.periodicIntervalMinutes == option.intervalMinutes
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                scope.launch { controller.updateSyncFrequency(option.intervalMinutes) }
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = selected,
                            onClick = {
                                scope.launch { controller.updateSyncFrequency(option.intervalMinutes) }
                            }
                        )
                        Column(modifier = Modifier.padding(start = 8.dp)) {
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
            }
        }

        // Security Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Security", style = MaterialTheme.typography.titleMedium)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Biometric App Lock")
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
                OutlinedButton(onClick = { showRotateDialog = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Change Vault Passphrase")
                }
                Button(onClick = { scope.launch { controller.lockNow() } }, modifier = Modifier.fillMaxWidth()) {
                    Text("Lock Now")
                }
            }
        }

        // Provider Card (redacted — never displays secret keys)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Storage Bucket", style = MaterialTheme.typography.titleMedium)
                Text(controller.bucketSummary, style = MaterialTheme.typography.bodySmall)
            }
        }

        // Connected Devices Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Connected Devices (${devices.size})", style = MaterialTheme.typography.titleMedium)
                devices.forEach { d ->
                    Text("${d.friendlyName} • v${d.appVersion}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // Diagnostics & Repair Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Diagnostics & Repair", style = MaterialTheme.typography.titleMedium)
                OutlinedButton(
                    onClick = { scope.launch { controller.rebuildLocalIndex() } },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Rebuild Local Index from Bucket") }
                OutlinedButton(
                    onClick = { scope.launch { controller.generateRedactedUsageReport() } },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Export Redacted Usage Report") }
                report?.let { text ->
                    Text(text, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
