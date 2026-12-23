package com.calebms.ciphersilo.feature.rules

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BackupSourceType
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.NetworkConstraint
import com.calebms.ciphersilo.core.model.SyncPreferences
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.coroutines.launch
import java.util.ArrayDeque

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupRulesScreen(
    controller: RulesController,
    onPickSafFolder: () -> Unit,
    onAddRootDownloadsRule: () -> Unit,
    onShowSnackbar: (String) -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val rules by controller.rules.collectAsState(initial = emptyList())
    val allFolders by controller.folders.collectAsState(initial = emptyList())
    val prefs by controller.syncPreferences.collectAsState(initial = SyncPreferences())
    val message by controller.message.collectAsState()
    var pickingRule by remember { mutableStateOf<BackupRule?>(null) }

    LaunchedEffect(message) {
        message?.let { msg ->
            onShowSnackbar(msg)
            controller.dismissMessage()
        }
    }

    pickingRule?.let { targetRule ->
        RuleDestinationFolderSheet(
            rule = targetRule,
            allFolders = allFolders,
            onDismiss = { pickingRule = null },
            onSelectFolder = { folder ->
                pickingRule = null
                scope.launch {
                    controller.remapTargetFolder(targetRule, folder.folderId, folder.name)
                }
            },
            onCreateFolder = { parentId, name ->
                controller.createFolder(parentId, name)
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
            "Backup Rules",
            style = MaterialTheme.typography.headlineMedium,
            modifier = Modifier.padding(top = 4.dp)
        )

        // Sync constraints card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Sync Constraints", style = MaterialTheme.typography.titleMedium)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(Icons.Rounded.Wifi, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Wi-Fi only", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Avoid cellular data charges during backups",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = prefs.networkConstraint == NetworkConstraint.WIFI_ONLY,
                        onCheckedChange = { wifiOnly ->
                            scope.launch {
                                controller.updateSyncPreferences(
                                    prefs.copy(
                                        networkConstraint = if (wifiOnly) NetworkConstraint.WIFI_ONLY else NetworkConstraint.WIFI_AND_MOBILE
                                    )
                                )
                                onShowSnackbar(if (wifiOnly) "Wi-Fi only enabled" else "Mobile data allowed")
                            }
                        }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(Icons.Rounded.BatteryChargingFull, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Require charging", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Run scheduled backups only when plugged in",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = prefs.requireCharging,
                        onCheckedChange = { charging ->
                            scope.launch {
                                controller.updateSyncPreferences(prefs.copy(requireCharging = charging))
                                onShowSnackbar(if (charging) "Charging required" else "Runs on battery too")
                            }
                        }
                    )
                }
            }
        }

        rules.forEach { rule ->
            val requiresSafOnPlay = !controller.allowAllFilesAccess && rule.sourceType == BackupSourceType.FS_PATH
            val destinationLabel = remember(allFolders, rule.targetFolderId) {
                resolveRuleFolderLabel(allFolders, rule.targetFolderId)
            }
            RuleCard(
                rule = rule,
                destinationLabel = destinationLabel,
                requiresSafOnPlay = requiresSafOnPlay,
                onPickDestination = { pickingRule = rule },
                onToggleEnabled = { enabled ->
                    if (enabled && requiresSafOnPlay) {
                        onShowSnackbar("Select a Downloads subfolder via SAF on Google Play builds.")
                        onPickSafFolder()
                    } else {
                        scope.launch {
                            controller.toggleRuleEnabled(rule, enabled)
                            onShowSnackbar("${rule.sourceLabel} ${if (enabled) "enabled" else "paused"}")
                        }
                    }
                },
                onToggleVideos = { include ->
                    scope.launch { controller.toggleIncludeVideos(rule, include) }
                },
                onDelete = {
                    scope.launch {
                        controller.deleteRule(rule.ruleId)
                        onShowSnackbar("Removed rule: ${rule.sourceLabel}")
                    }
                }
            )
        }

        FilledTonalButton(
            onClick = onPickSafFolder,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(14.dp)
        ) {
            Icon(Icons.Rounded.CreateNewFolder, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Add Folder")
        }

        if (controller.allowAllFilesAccess) {
            OutlinedButton(
                onClick = onAddRootDownloadsRule,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Rounded.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Add Root Downloads/ (FOSS)")
            }
        } else {
            OutlinedButton(
                onClick = onPickSafFolder,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Rounded.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Add Downloads Subfolder (SAF)")
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top
            ) {
                Icon(
                    Icons.Rounded.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    if (controller.allowAllFilesAccess) {
                        "FOSS build: You can back up MediaStore collections, SAF subfolders, or grant All Files Access for root Downloads/."
                    } else {
                        "Google Play build: Backs up MediaStore collections and SAF subfolders without requesting broad All Files Access."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun RuleCard(
    rule: BackupRule,
    destinationLabel: String,
    requiresSafOnPlay: Boolean = false,
    onPickDestination: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleVideos: (Boolean) -> Unit,
    onDelete: () -> Unit
) {
    val icon: ImageVector = when {
        rule.sourceIdentifier.contains("Camera", ignoreCase = true) -> Icons.Rounded.CameraAlt
        rule.sourceType == BackupSourceType.MEDIASTORE_BUCKET -> Icons.Rounded.PhotoLibrary
        else -> Icons.Rounded.Folder
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        if (requiresSafOnPlay) "Downloads subfolder (SAF required)" else rule.sourceLabel,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        rule.sourceIdentifier,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis
                    )
                }
                Switch(checked = rule.enabled, onCheckedChange = onToggleEnabled)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Surface(
                    onClick = onPickDestination,
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(
                        modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = "→ $destinationLabel",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Icon(
                            imageVector = Icons.Rounded.ArrowDropDown,
                            contentDescription = "Change destination folder",
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        "Videos",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Switch(checked = rule.includeVideos, onCheckedChange = onToggleVideos)
                    TextButton(onClick = onDelete) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remove rule", modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

private data class RuleFolderNode(val folder: VaultFolder, val depth: Int)

private fun buildRuleFolderTree(allFolders: List<VaultFolder>): List<RuleFolderNode> {
    val active = allFolders.filter { !it.isDeleted }
    if (active.isEmpty()) return emptyList()
    val byParent = active.groupBy { it.parentId }
    val roots = active
        .filter { it.isMainRoot || it.parentId == null }
        .sortedWith(compareByDescending<VaultFolder> { it.isMainRoot }.thenBy { it.name.lowercase() })
    val visited = mutableSetOf<String>()
    val out = mutableListOf<RuleFolderNode>()
    fun dfs(folder: VaultFolder, depth: Int) {
        if (!visited.add(folder.folderId)) return
        out.add(RuleFolderNode(folder, depth))
        byParent[folder.folderId].orEmpty()
            .sortedBy { it.name.lowercase() }
            .forEach { dfs(it, depth + 1) }
    }
    roots.forEach { dfs(it, 0) }
    active.sortedBy { it.name.lowercase() }.forEach { if (it.folderId !in visited) dfs(it, 0) }
    return out
}

private fun resolveRuleFolderLabel(allFolders: List<VaultFolder>, folderId: String): String {
    if (folderId == "main-root" && allFolders.isEmpty()) return "Main"
    val byId = allFolders.associateBy { it.folderId }
    val folder = byId[folderId] ?: return if (folderId == "main-root") "Main" else "Main"
    if (folder.isMainRoot) return folder.name
    val parts = mutableListOf<String>()
    val visited = mutableSetOf<String>()
    var cur: VaultFolder? = folder
    while (cur != null && visited.add(cur.folderId)) {
        parts.add(cur.name)
        cur = cur.parentId?.let { byId[it] }
    }
    return parts.asReversed().joinToString(" › ")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RuleDestinationFolderSheet(
    rule: BackupRule,
    allFolders: List<VaultFolder>,
    onDismiss: () -> Unit,
    onSelectFolder: (VaultFolder) -> Unit,
    onCreateFolder: suspend (parentId: String, name: String) -> CipherSiloResult<VaultFolder>
) {
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val tree = remember(allFolders) { buildRuleFolderTree(allFolders) }
    val rootFolderId = remember(allFolders) {
        allFolders.firstOrNull { it.isMainRoot && !it.isDeleted }?.folderId ?: "main-root"
    }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var createError by remember { mutableStateOf<String?>(null) }

    if (showNewFolderDialog) {
        AlertDialog(
            onDismissRequest = { showNewFolderDialog = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("New Destination Folder") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = newFolderName,
                        onValueChange = {
                            newFolderName = it
                            createError = null
                        },
                        label = { Text("Folder name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().imePadding()
                    )
                    createError?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = newFolderName.isNotBlank(),
                    onClick = {
                        val trimmed = newFolderName.trim()
                        val parentId = if (allFolders.any { it.folderId == rule.targetFolderId && !it.isDeleted }) {
                            rule.targetFolderId
                        } else {
                            rootFolderId
                        }
                        scope.launch {
                            when (val res = onCreateFolder(parentId, trimmed)) {
                                is CipherSiloResult.Success -> {
                                    newFolderName = ""
                                    showNewFolderDialog = false
                                    onSelectFolder(res.value)
                                }
                                is CipherSiloResult.Failure -> createError = res.error.message
                            }
                        }
                    }
                ) { Text("Create & Use") }
            },
            dismissButton = {
                TextButton(onClick = { showNewFolderDialog = false }) { Text("Cancel") }
            }
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Backup Destination", style = MaterialTheme.typography.titleLarge)
                    Text(
                        "Choose where \"${rule.sourceLabel}\" uploads",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = {
                    createError = null
                    showNewFolderDialog = true
                }) {
                    Icon(Icons.Rounded.CreateNewFolder, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("New")
                }
            }

            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(items = tree, key = { it.folder.folderId }) { node ->
                    val isCurrent = node.folder.folderId == rule.targetFolderId
                    Surface(
                        onClick = { onSelectFolder(node.folder) },
                        shape = RoundedCornerShape(12.dp),
                        color = if (isCurrent) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainer
                        },
                        border = BorderStroke(
                            1.dp,
                            if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = (12 + node.depth * 18).dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Folder,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = node.folder.name,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            if (isCurrent) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = "Selected destination",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
