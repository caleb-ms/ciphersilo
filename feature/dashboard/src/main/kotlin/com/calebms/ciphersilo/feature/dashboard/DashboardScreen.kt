package com.calebms.ciphersilo.feature.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.core.model.SyncState
import com.calebms.ciphersilo.core.model.TransferDirection
import com.calebms.ciphersilo.core.model.TransferStatus
import com.calebms.ciphersilo.core.model.TransferTask
import com.calebms.ciphersilo.core.model.UsageSummary
import com.calebms.ciphersilo.core.model.UsageTimeframe
import kotlinx.coroutines.launch

private const val DEFAULT_VISIBLE_TRANSFERS = 25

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
    var showAllTransfers by rememberSaveable { mutableStateOf(false) }

    val activeTasks = queue
        .filter {
            it.status == TransferStatus.RUNNING ||
                it.status == TransferStatus.QUEUED ||
                it.status == TransferStatus.PAUSED ||
                it.status == TransferStatus.FAILED
        }
        .sortedWith(compareBy({ transferSortOrder(it.status) }, { it.createdAtEpochMs }))

    val visibleTasks = if (showAllTransfers) activeTasks else activeTasks.take(DEFAULT_VISIBLE_TRANSFERS)
    val isPaused = !syncState.isSyncing && (
        syncState.statusMessage.contains("Paused", ignoreCase = true) ||
            activeTasks.any { it.status == TransferStatus.PAUSED }
        )

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "header") {
            Text("Dashboard", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        }

        if (banner != null) {
            item(key = "banner") {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(banner.orEmpty(), modifier = Modifier.weight(1f))
                        TextButton(onClick = { controller.dismissBanner() }) { Text("Dismiss") }
                    }
                }
            }
        }

        item(key = "hero") {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        when {
                            syncState.isSyncing -> "Syncing..."
                            isPaused -> "Sync Paused"
                            else -> "Vault Ready"
                        },
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text(
                        syncState.statusMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (syncState.isSyncing) {
                            Button(
                                onClick = { scope.launch { controller.pauseSync() } },
                                modifier = Modifier.weight(1f)
                            ) { Text("Pause Sync") }
                        } else {
                            Button(
                                onClick = { scope.launch { controller.syncNow() } },
                                modifier = Modifier.weight(1f)
                            ) { Text(if (isPaused) "Resume Sync" else "Sync Now") }
                        }
                        OutlinedButton(
                            onClick = onRequestManualFilePicker,
                            modifier = Modifier.weight(1f)
                        ) { Text("Manually Back Up") }
                    }
                }
            }
        }

        item(key = "usage") {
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
        }

        item(key = "transfers-header") {
            Text("Active Transfers (${activeTasks.size})", style = MaterialTheme.typography.titleMedium)
        }

        if (activeTasks.isEmpty()) {
            item(key = "transfers-empty") {
                Text("No active uploads or downloads.", style = MaterialTheme.typography.bodySmall)
            }
        } else {
            items(items = visibleTasks, key = { it.taskId }) { task ->
                TransferRowCard(
                    task = task,
                    onPause = { scope.launch { controller.pauseTransfer(task.taskId) } },
                    onCancel = { scope.launch { controller.cancelTransfer(task.taskId) } }
                )
            }

            if (activeTasks.size > DEFAULT_VISIBLE_TRANSFERS) {
                item(key = "transfers-toggle") {
                    TextButton(
                        onClick = { showAllTransfers = !showAllTransfers },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (showAllTransfers) {
                                "Show fewer transfers"
                            } else {
                                "Show all ${activeTasks.size} transfers"
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TransferRowCard(
    task: TransferTask,
    onPause: () -> Unit,
    onCancel: () -> Unit
) {
    val fileLabel = task.displayName
        .ifBlank { task.localUri.substringAfterLast('/').substringAfterLast(':') }
        .ifBlank { "Pending file" }
    val directionLabel = when (task.direction) {
        TransferDirection.UPLOAD -> if (task.status == TransferStatus.RUNNING) "Uploading" else "Upload"
        TransferDirection.DOWNLOAD -> if (task.status == TransferStatus.RUNNING) "Downloading" else "Download"
    }
    val progress = if (task.totalBytes > 0L) {
        (task.bytesTransferred.toFloat() / task.totalBytes.toFloat()).coerceIn(0f, 1f)
    } else 0f

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = fileLabel,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis
            )
            Text(
                text = "$directionLabel • ${formatTransferSubtitle(task)}",
                style = MaterialTheme.typography.bodySmall,
                color = if (task.status == TransferStatus.FAILED) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (task.status == TransferStatus.RUNNING || task.status == TransferStatus.QUEUED) {
                    TextButton(onClick = onPause) { Text("Pause") }
                }
                TextButton(onClick = onCancel) { Text("Cancel") }
            }
        }
    }
}

private fun transferSortOrder(status: TransferStatus): Int = when (status) {
    TransferStatus.RUNNING -> 0
    TransferStatus.QUEUED -> 1
    TransferStatus.PAUSED -> 2
    TransferStatus.FAILED -> 3
    TransferStatus.COMPLETED -> 4
    TransferStatus.CANCELLED -> 5
}

fun formatTransferSubtitle(task: TransferTask): String {
    val total = formatBytes(task.totalBytes)
    val transferred = formatBytes(task.bytesTransferred)
    return when (task.status) {
        TransferStatus.RUNNING -> {
            val pct = if (task.totalBytes > 0L) {
                ((task.bytesTransferred * 100L) / task.totalBytes).coerceIn(0L, 100L)
            } else 0L
            "$transferred / $total ($pct%)"
        }
        TransferStatus.QUEUED -> "$total · Queued"
        TransferStatus.PAUSED -> "$transferred / $total · Paused"
        TransferStatus.FAILED -> {
            val reason = task.lastError?.take(60)?.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
            "$total · Failed$reason"
        }
        TransferStatus.COMPLETED -> "$total · Completed"
        TransferStatus.CANCELLED -> "Cancelled"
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
