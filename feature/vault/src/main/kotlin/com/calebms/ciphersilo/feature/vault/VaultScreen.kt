package com.calebms.ciphersilo.feature.vault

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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
fun VaultScreen(
    controller: VaultBrowserController,
    onOpenLocalFile: (localUri: String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val uiState by controller.state.collectAsState()
    val folders by controller.childFolders.collectAsState(initial = emptyList())
    val files by controller.filesInCurrentFolder.collectAsState(initial = emptyList())

    var showCreateDialog by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }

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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(uiState.currentFolderName, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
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

        uiState.message?.let { msg ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(msg, modifier = Modifier.weight(1f))
                    TextButton(onClick = { controller.dismissMessage() }) { Text("OK") }
                }
            }
        }

        if (uiState.selectedFileIds.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("${uiState.selectedFileIds.size} selected", modifier = Modifier.weight(1f).align(Alignment.CenterVertically))
                    TextButton(onClick = { scope.launch { controller.downloadSelectedFiles() } }) { Text("Download") }
                    TextButton(onClick = { scope.launch { controller.deleteSelectedFiles() } }) { Text("Delete") }
                    TextButton(onClick = { controller.clearSelection() }) { Text("Clear") }
                }
            }
        }

        folders.forEach { folder ->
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

        files.forEach { file ->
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
                        Text(file.displayName, style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "${formatPlainBytes(file.plainSizeBytes)} • ${file.localPresenceState.name}",
                            style = MaterialTheme.typography.bodySmall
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
