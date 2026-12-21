package com.calebms.ciphersilo.feature.vault

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderSpecial
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.coroutines.launch

sealed interface MoveTarget {
    data class Files(
        val fileIds: List<String>,
        val commonCurrentFolderId: String?
    ) : MoveTarget

    data class Folder(
        val folder: VaultFolder
    ) : MoveTarget
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoveDestinationSheet(
    target: MoveTarget,
    allFolders: List<VaultFolder>,
    onDismiss: () -> Unit,
    onSelectDestination: (VaultFolder) -> Unit,
    onCreateFolder: suspend (parentId: String, name: String) -> CipherSiloResult<VaultFolder>
) {
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val treeNodes = remember(allFolders) { buildFlattenedFolderTree(allFolders) }
    val rootFolder = remember(allFolders) {
        allFolders.firstOrNull { it.isMainRoot && !it.isDeleted } ?: treeNodes.firstOrNull()?.folder
    }

    val disabledIds = remember(target, allFolders) {
        when (target) {
            is MoveTarget.Files -> setOfNotNull(target.commonCurrentFolderId)
            is MoveTarget.Folder -> collectInvalidFolderMoveTargets(allFolders, target.folder.folderId)
        }
    }

    var showInlineCreate by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var createError by remember { mutableStateOf<String?>(null) }
    var isCreating by remember { mutableStateOf(false) }

    val sheetTitle = when (target) {
        is MoveTarget.Files -> {
            if (target.fileIds.size == 1) "Move 1 file to…" else "Move ${target.fileIds.size} files to…"
        }
        is MoveTarget.Folder -> "Move \"${target.folder.name}\" to…"
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = sheetTitle,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = {
                        showInlineCreate = !showInlineCreate
                        createError = null
                    }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CreateNewFolder,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("New Folder")
                }
            }

            if (showInlineCreate && rootFolder != null) {
                val createParentId = when (target) {
                    is MoveTarget.Files -> target.commonCurrentFolderId ?: rootFolder.folderId
                    is MoveTarget.Folder -> rootFolder.folderId
                }
                val createParentName = allFolders.firstOrNull { it.folderId == createParentId }?.name ?: rootFolder.name
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = newFolderName,
                        onValueChange = {
                            newFolderName = it
                            createError = null
                        },
                        label = { Text("New folder inside $createParentName") },
                        singleLine = true,
                        isError = createError != null,
                        supportingText = createError?.let { err -> { Text(err) } },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = {
                            showInlineCreate = false
                            newFolderName = ""
                            createError = null
                        }) { Text("Cancel") }
                        Spacer(Modifier.width(8.dp))
                        Button(
                            enabled = newFolderName.isNotBlank() && !isCreating,
                            onClick = {
                                val trimmed = newFolderName.trim()
                                isCreating = true
                                scope.launch {
                                    when (val res = onCreateFolder(createParentId, trimmed)) {
                                        is CipherSiloResult.Success -> {
                                            isCreating = false
                                            newFolderName = ""
                                            showInlineCreate = false
                                        }
                                        is CipherSiloResult.Failure -> {
                                            isCreating = false
                                            createError = res.error.message
                                        }
                                    }
                                }
                            }
                        ) { Text("Create") }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }

            if (treeNodes.isEmpty()) {
                Text(
                    text = "No folders available yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(items = treeNodes, key = { it.folder.folderId }) { node ->
                        val isDisabled = node.folder.folderId in disabledIds
                        val statusHint = when {
                            target is MoveTarget.Files && node.folder.folderId == target.commonCurrentFolderId -> "Current"
                            target is MoveTarget.Folder && node.folder.folderId == target.folder.parentId -> "Current"
                            isDisabled -> "Unavailable"
                            else -> null
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(enabled = !isDisabled) { onSelectDestination(node.folder) }
                                .alpha(if (isDisabled) 0.45f else 1f)
                                .padding(
                                    start = (12 + node.depth.coerceAtMost(6) * 20).dp,
                                    end = 12.dp,
                                    top = 12.dp,
                                    bottom = 12.dp
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = if (node.folder.isMainRoot) Icons.Rounded.FolderSpecial else Icons.Rounded.Folder,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                            Text(
                                text = node.folder.name,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (node.folder.isMainRoot) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            statusHint?.let { hint ->
                                Text(
                                    text = hint,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}
