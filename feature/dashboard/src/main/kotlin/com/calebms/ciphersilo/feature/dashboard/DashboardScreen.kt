package com.calebms.ciphersilo.feature.dashboard

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PauseCircle
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.core.model.ProviderPreset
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
    onRequestManualFilePicker: () -> Unit,
    bucketPreset: ProviderPreset = ProviderPreset.CUSTOM_S3,
    onShowSnackbar: (String) -> Unit = {},
    onShowActionSnackbar: (String, String, () -> Unit) -> Unit = { msg, _, _ -> onShowSnackbar(msg) }
) {
    val scope = rememberCoroutineScope()
    val syncState by controller.syncState.collectAsState(initial = SyncState())
    val timeframe by controller.selectedTimeframe.collectAsState()
    val usage by controller.usageSummary.collectAsState(
        initial = UsageSummary(timeframe, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L)
    )
    val queue by controller.transferQueue.collectAsState(initial = emptyList())
    val bannerEvent by controller.bannerEvent.collectAsState()
    var showAllTransfers by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(bannerEvent) {
        bannerEvent?.let { ev ->
            if (ev.canSyncOnceAnyway) {
                onShowActionSnackbar(ev.message, "Sync once anyway") {
                    scope.launch { controller.syncNow(ignoreConstraints = true) }
                }
            } else {
                onShowSnackbar(ev.message)
            }
            controller.dismissBanner()
        }
    }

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
    val hasError = !syncState.isSyncing && syncState.lastError != null

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "header") {
            Text(
                text = "Dashboard",
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        item(key = "hero") {
            HeroStatusCard(
                syncState = syncState,
                isPaused = isPaused,
                hasError = hasError,
                remainingCount = activeTasks.size,
                onSyncNow = { scope.launch { controller.syncNow() } },
                onPauseSync = { scope.launch { controller.pauseSync() } },
                onUploadFiles = onRequestManualFilePicker
            )
        }

        item(key = "usage") {
            UsageMetricsCard(
                timeframe = timeframe,
                usage = usage,
                bucketPreset = bucketPreset,
                onSelectTimeframe = { controller.selectTimeframe(it) }
            )
        }

        item(key = "transfers-header") {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 4.dp)
            ) {
                Text("Active Transfers", style = MaterialTheme.typography.titleMedium)
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (activeTasks.isEmpty()) {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    }
                ) {
                    Text(
                        text = "${activeTasks.size}",
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = if (activeTasks.isEmpty()) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        },
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 2.dp)
                    )
                }
            }
        }

        if (activeTasks.isEmpty()) {
            item(key = "transfers-empty") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(22.dp)
                        )
                        Text(
                            "Queue is clear — all backups are up to date.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(items = visibleTasks, key = { it.taskId }) { task ->
                TransferRowCard(
                    task = task,
                    isSyncing = syncState.isSyncing,
                    onPause = { scope.launch { controller.pauseTransfer(task.taskId) } },
                    onResume = { scope.launch { controller.resumeTransfer(task.taskId) } },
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

        item(key = "bottom-space") {
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun HeroStatusCard(
    syncState: SyncState,
    isPaused: Boolean,
    hasError: Boolean,
    remainingCount: Int,
    onSyncNow: () -> Unit,
    onPauseSync: () -> Unit,
    onUploadFiles: () -> Unit
) {
    val (statusLabel, statusIcon, pillBg, pillFg) = when {
        syncState.isSyncing -> Quad(
            "Syncing...",
            Icons.Rounded.Sync,
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer
        )
        hasError -> Quad(
            "Attention Needed",
            Icons.Rounded.ErrorOutline,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer
        )
        isPaused -> Quad(
            "Sync Paused",
            Icons.Rounded.PauseCircle,
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer
        )
        else -> Quad(
            "Vault Ready",
            Icons.Rounded.CheckCircle,
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer
        )
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = pillBg
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = statusIcon,
                            contentDescription = null,
                            tint = pillFg,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = statusLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = pillFg
                        )
                    }
                }
                if (remainingCount > 0) {
                    Text(
                        text = "$remainingCount remaining",
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Text(
                text = syncState.statusMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            if (syncState.isSyncing) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(999.dp)),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (syncState.isSyncing) {
                    Button(
                        onClick = onPauseSync,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Pause Sync")
                    }
                } else {
                    Button(
                        onClick = onSyncNow,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            if (isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Sync,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (isPaused) "Resume" else "Sync Now")
                    }
                }
                OutlinedButton(
                    onClick = onUploadFiles,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Rounded.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Upload")
                }
            }
        }
    }
}

@Composable
private fun UsageMetricsCard(
    timeframe: UsageTimeframe,
    usage: UsageSummary,
    bucketPreset: ProviderPreset,
    onSelectTimeframe: (UsageTimeframe) -> Unit
) {
    val isWebDav = bucketPreset == ProviderPreset.WEBDAV
    val isGoogleDrive = bucketPreset == ProviderPreset.GOOGLE_DRIVE
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Usage Overview", style = MaterialTheme.typography.titleMedium)
                Text(
                    "On-device ledger",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                UsageTimeframe.entries.forEach { tf ->
                    FilterChip(
                        selected = timeframe == tf,
                        onClick = { onSelectTimeframe(tf) },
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

            // 2x2 metric tile grid with tabular numerals
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MetricTile(
                    icon = Icons.Rounded.Storage,
                    label = "Vault Storage",
                    value = formatBytes(usage.totalVaultPlainBytes),
                    sublabel = "${usage.totalFiles} files",
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    icon = Icons.Rounded.ArrowUpward,
                    label = when {
                        isGoogleDrive -> "Upload / Update"
                        isWebDav -> "Write Requests"
                        else -> "Class A Ops"
                    },
                    value = "${usage.classAOps}",
                    sublabel = when {
                        isGoogleDrive -> "UPLOAD / UPDATE"
                        isWebDav -> "PUT / MKCOL / LIST"
                        else -> "Writes / Lists"
                    },
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MetricTile(
                    icon = Icons.Rounded.ArrowDownward,
                    label = when {
                        isGoogleDrive -> "Read / List"
                        isWebDav -> "Read Requests"
                        else -> "Class B Ops"
                    },
                    value = "${usage.classBOps}",
                    sublabel = when {
                        isGoogleDrive -> "GET / LIST"
                        isWebDav -> "GET / HEAD"
                        else -> "Reads / Heads"
                    },
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    icon = Icons.Rounded.SwapVert,
                    label = "Bandwidth",
                    value = formatBytes(usage.bytesUploaded),
                    sublabel = "↓ ${formatBytes(usage.bytesDownloaded)}",
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun MetricTile(
    icon: ImageVector,
    label: String,
    value: String,
    sublabel: String,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(15.dp)
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = sublabel,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun TransferRowCard(
    task: TransferTask,
    isSyncing: Boolean,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit
) {
    val fileLabel = task.displayName
        .ifBlank { task.localUri.substringAfterLast('/').substringAfterLast(':') }
        .ifBlank { "Pending file" }
    val effectiveStatus = if (task.direction == TransferDirection.UPLOAD && !isSyncing && task.status == TransferStatus.RUNNING) {
        TransferStatus.QUEUED
    } else {
        task.status
    }
    val effectiveTask = if (effectiveStatus != task.status) task.copy(status = effectiveStatus) else task
    val directionLabel = when (task.direction) {
        TransferDirection.UPLOAD -> if (effectiveStatus == TransferStatus.RUNNING) "Uploading" else "Upload"
        TransferDirection.DOWNLOAD -> if (effectiveStatus == TransferStatus.RUNNING) "Downloading" else "Download"
    }
    val rawProgress = if (task.totalBytes > 0L) {
        (task.bytesTransferred.toFloat() / task.totalBytes.toFloat()).coerceIn(0f, 1f)
    } else 0f
    val animatedProgress by animateFloatAsState(targetValue = rawProgress, label = "transferProgress")
    val fileIcon = transferFileIcon(task.mimeType, fileLabel)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = fileIcon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = fileLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis
                    )
                    Text(
                        text = "$directionLabel • ${formatTransferSubtitle(effectiveTask)}",
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = when (effectiveStatus) {
                            TransferStatus.FAILED -> MaterialTheme.colorScheme.error
                            TransferStatus.PAUSED -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                when (effectiveStatus) {
                    TransferStatus.RUNNING, TransferStatus.QUEUED -> {
                        IconButton(onClick = onPause, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Rounded.Pause, contentDescription = "Pause transfer", modifier = Modifier.size(20.dp))
                        }
                    }
                    TransferStatus.PAUSED -> {
                        IconButton(onClick = onResume, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = "Resume transfer", modifier = Modifier.size(20.dp))
                        }
                    }
                    TransferStatus.FAILED -> {
                        IconButton(onClick = onResume, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Retry transfer", modifier = Modifier.size(20.dp))
                        }
                    }
                    else -> Unit
                }
                IconButton(onClick = onCancel, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.Close, contentDescription = "Cancel transfer", modifier = Modifier.size(20.dp))
                }
            }

            LinearProgressIndicator(
                progress = { animatedProgress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(RoundedCornerShape(999.dp)),
                color = if (task.status == TransferStatus.FAILED) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                },
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
            )
        }
    }
}

private fun transferFileIcon(mimeType: String, name: String): ImageVector {
    val lowerMime = mimeType.lowercase()
    val lowerName = name.lowercase()
    return when {
        lowerMime.startsWith("image/") ||
            lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg") ||
            lowerName.endsWith(".png") || lowerName.endsWith(".webp") || lowerName.endsWith(".heic") ->
            Icons.Rounded.Image
        lowerMime.startsWith("video/") ||
            lowerName.endsWith(".mp4") || lowerName.endsWith(".mkv") || lowerName.endsWith(".mov") ->
            Icons.Rounded.Videocam
        else -> Icons.Rounded.Description
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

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
