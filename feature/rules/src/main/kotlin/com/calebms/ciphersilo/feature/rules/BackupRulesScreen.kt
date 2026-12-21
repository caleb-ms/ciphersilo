package com.calebms.ciphersilo.feature.rules

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BackupSourceType
import com.calebms.ciphersilo.core.model.NetworkConstraint
import com.calebms.ciphersilo.core.model.SyncPreferences
import kotlinx.coroutines.launch

@Composable
fun BackupRulesScreen(
    controller: RulesController,
    onPickSafFolder: () -> Unit,
    onAddRootDownloadsRule: () -> Unit,
    onShowSnackbar: (String) -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val rules by controller.rules.collectAsState(initial = emptyList())
    val prefs by controller.syncPreferences.collectAsState(initial = SyncPreferences())
    val message by controller.message.collectAsState()

    LaunchedEffect(message) {
        message?.let { msg ->
            onShowSnackbar(msg)
            controller.dismissMessage()
        }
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
            RuleCard(
                rule = rule,
                requiresSafOnPlay = requiresSafOnPlay,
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
    requiresSafOnPlay: Boolean = false,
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
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {
                    Text(
                        text = "→ ${if (rule.targetFolderId == "main-root") "Main" else rule.targetFolderId}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                    )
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
