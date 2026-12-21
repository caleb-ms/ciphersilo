package com.calebms.ciphersilo.feature.vault

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.core.model.LocalPresenceState
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultScreen(
    controller: VaultBrowserController,
    onOpenLocalFile: (localUri: String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val uiState by controller.state.collectAsState()
    val folders by controller.childFolders.collectAsState(initial = emptyList())
    val files by controller.filesInCurrentFolder.collectAsState(initial = emptyList())
    val pendingUploads by controller.pendingUploadsInCurrentFolder.collectAsState(initial = emptyList())

    var showCreateDialog by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }

    LaunchedEffect(controller) {
        controller.ensureMainRootResolved()
    }

    uiState.pendingDeletionWarning?.let { warning ->
        AlertDialog(
            onDismissRequest = { controller.dismissDeleteWarning() },
            title = { Text("Delete \"${warning.folderName}\"?") },
            text = {
                Text(
                    "This removes ${warning.nestedFolderCount} subfolder(s) and ${warning.fileCount} item(s) " +
                        "(${formatPlainBytes(warning.totalPlainSizeBytes)}) from your encrypted vault."
                )
            },
            confirmButton = {
                Button(onClick = { scope.launch { controller.confirmDeleteFolder() } }) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { controller.dismissDeleteWarning() }) { Text("Cancel") }
            }
        )
    }

    if (showCreateDialog) {
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            title = { Text("New Folder") },
            text = {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = { newFolderName = it },
                    label = { Text("Folder name") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    val name = newFolderName
                    newFolderName = ""
                    showCreateDialog = false
                    scope.launch { controller.createFolder(name) }
                }) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showCreateDialog = false }) { Text("Cancel") }
            }
        )
    }

    PullToRefreshBox(
        isRefreshing = uiState.isRefreshing,
        onRefresh = { scope.launch { controller.refreshFromBucket() } },
        modifier = Modifier.fillMaxSize()
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        uiState.currentFolderName,
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Row {
                        if (uiState.canNavigateUp) {
                            TextButton(onClick = { controller.navigateUp() }) { Text("Up") }
                        }
                        TextButton(onClick = { controller.toggleViewMode() }) {
                            Text(if (uiState.viewMode == VaultViewMode.LIST) "Grid" else "List")
                        }
                        TextButton(onClick = { showCreateDialog = true }) { Text("+ Folder") }
                    }
                }
            }

            uiState.message?.let { msg ->
                item(key = "message") {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(msg, modifier = Modifier.weight(1f))
                            TextButton(onClick = { controller.dismissMessage() }) { Text("OK") }
                        }
                    }
                }
            }

            if (uiState.selectedFileIds.isNotEmpty()) {
                item(key = "selection-bar") {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                "${uiState.selectedFileIds.size} selected",
                                modifier = Modifier.weight(1f).align(Alignment.CenterVertically)
                            )
                            TextButton(onClick = { scope.launch { controller.downloadSelectedFiles() } }) { Text("Download") }
                            TextButton(onClick = { scope.launch { controller.deleteSelectedFiles() } }) { Text("Delete") }
                            TextButton(onClick = { controller.clearSelection() }) { Text("Clear") }
                        }
                    }
                }
            }

            items(items = folders, key = { "folder-${it.folderId}" }) { folder ->
                Card(modifier = Modifier.fillMaxWidth(), onClick = { controller.openFolder(folder) }) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Folder: ${folder.name}", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        if (!folder.isMainRoot) {
                            TextButton(onClick = { scope.launch { controller.requestDeleteFolder(folder.folderId) } }) {
                                Text("Delete")
                            }
                        }
                    }
                }
            }

            items(items = files, key = { "file-${it.fileId}" }) { file ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Checkbox(
                            checked = file.fileId in uiState.selectedFileIds,
                            onCheckedChange = { controller.toggleSelectFile(file.fileId) }
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = file.displayName,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.MiddleEllipsis
                            )
                            Text(
                                text = "${formatPlainBytes(file.plainSizeBytes)} • ${file.presenceLabel()}",
                                style = MaterialTheme.typography.bodySmall,
                                color = when (file.localPresenceState) {
                                    LocalPresenceState.LOCAL_AND_BACKED_UP -> MaterialTheme.colorScheme.primary
                                    LocalPresenceState.CLOUD_ONLY -> MaterialTheme.colorScheme.onSurfaceVariant
                                    LocalPresenceState.PENDING_UPLOAD -> MaterialTheme.colorScheme.secondary
                                    LocalPresenceState.CONFLICT -> MaterialTheme.colorScheme.error
                                }
                            )
                        }
                        if (file.shouldShowOpenLocalButton() && file.localUri != null) {
                            OutlinedButton(onClick = { onOpenLocalFile(file.localUri!!) }) {
                                Text("Open Local")
                            }
                        } else if (file.shouldShowDownloadButton()) {
                            Button(onClick = { scope.launch { controller.downloadFile(file.fileId) } }) {
                                Text("Download")
                            }
                        }
                    }
                }
            }

            if (pendingUploads.isNotEmpty()) {
                item(key = "pending-header") {
                    Text(
                        "Uploading / Pending (${pendingUploads.size})",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
                items(items = pendingUploads.take(20), key = { "pending-${it.taskId}" }) { task ->
                    val label = task.displayName
                        .ifBlank { task.localUri.substringAfterLast('/').substringAfterLast(':') }
                        .ifBlank { "Pending upload" }
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.MiddleEllipsis
                            )
                            Text(
                                text = "${formatPlainBytes(task.totalBytes)} • Uploading / Pending",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                }
            }

            if (folders.isEmpty() && files.isEmpty() && pendingUploads.isEmpty()) {
                item(key = "empty-state") {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "No files here yet. Pull down to refresh from your bucket or wait for uploads to finish.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(20.dp)
                        )
                    }
                }
            }
        }
    }
}

private fun formatPlainBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "%.1f KiB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return "%.1f MiB".format(mb)
    return "%.2f GiB".format(mb / 1024.0)
}
