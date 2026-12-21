package com.calebms.ciphersilo.feature.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.core.model.SyncState
import com.calebms.ciphersilo.core.model.TransferStatus
import com.calebms.ciphersilo.core.model.UsageSummary
import com.calebms.ciphersilo.core.model.UsageTimeframe
import kotlinx.coroutines.launch

@Composable
fun DashboardScreen(
    controller: DashboardController,
    onRequestManualFilePicker: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val syncState by controller.syncState.collectAsState(initial = SyncState())
    val timeframe by controller.selectedTimeframe.collectAsState()
    val usage by controller.usageSummary.collectAsState(
        initial = UsageSummary(timeframe, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L)
    )
    val queue by controller.transferQueue.collectAsState(initial = emptyList())
    val banner by controller.statusBanner.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Dashboard", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)

        banner?.let { msg ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(msg, modifier = Modifier.weight(1f))
                    TextButton(onClick = { controller.dismissBanner() }) { Text("Dismiss") }
                }
            }
        }

        // Sync Hero Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (syncState.isSyncing) "Syncing..." else "Vault Ready",
                    style = MaterialTheme.typography.titleLarge
                )
                Text(syncState.statusMessage, style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { scope.launch { controller.syncNow() } },
                        enabled = !syncState.isSyncing,
                        modifier = Modifier.weight(1f)
                    ) { Text("Sync Now") }
                    OutlinedButton(
                        onClick = onRequestManualFilePicker,
                        modifier = Modifier.weight(1f)
                    ) { Text("Manually Back Up") }
                }
            }
        }

        // Tier 1 Local Usage Ledger Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Usage (Tracked by this device)", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    UsageTimeframe.entries.forEach { tf ->
                        FilterChip(
                            selected = timeframe == tf,
                            onClick = { controller.selectTimeframe(tf) },
                            label = {
                                Text(
                                    when (tf) {
                                        UsageTimeframe.TODAY -> "24h"
                                        UsageTimeframe.LAST_7_DAYS -> "7d"
                                        UsageTimeframe.LAST_30_DAYS -> "30d"
                                        UsageTimeframe.ALL_TIME -> "All"
                                    }
                                )
                            }
                        )
                    }
                }
                Text("Vault Storage: ${formatBytes(usage.totalVaultPlainBytes)} (${usage.totalFiles} files)")
                Text("Class A Ops: ${usage.classAOps}  •  Class B Ops: ${usage.classBOps}")
                Text("Uploaded: ${formatBytes(usage.bytesUploaded)}  •  Downloaded: ${formatBytes(usage.bytesDownloaded)}")
            }
        }

        // Active Transfer Queue
        val activeTasks = queue.filter { it.status == TransferStatus.QUEUED || it.status == TransferStatus.RUNNING || it.status == TransferStatus.PAUSED }
        Text("Active Transfers (${activeTasks.size})", style = MaterialTheme.typography.titleMedium)
        if (activeTasks.isEmpty()) {
            Text("No active uploads or downloads.", style = MaterialTheme.typography.bodySmall)
        } else {
            activeTasks.forEach { task ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${task.direction.name} • ${task.status.name}")
                        val progress = if (task.totalBytes > 0L) {
                            (task.bytesTransferred.toFloat() / task.totalBytes.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { scope.launch { controller.pauseTransfer(task.taskId) } }) {
                                Text("Pause")
                            }
                            TextButton(onClick = { scope.launch { controller.cancelTransfer(task.taskId) } }) {
                                Text("Cancel")
                            }
                        }
                    }
                }
            }
        }
    }
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "%.1f KiB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return "%.1f MiB".format(mb)
    return "%.2f GiB".format(mb / 1024.0)
}
