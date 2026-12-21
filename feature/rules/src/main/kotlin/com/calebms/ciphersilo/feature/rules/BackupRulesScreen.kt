package com.calebms.ciphersilo.feature.rules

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.core.model.BackupSourceType
import com.calebms.ciphersilo.core.model.NetworkConstraint
import com.calebms.ciphersilo.core.model.SyncPreferences
import kotlinx.coroutines.launch

@Composable
fun BackupRulesScreen(
    controller: RulesController,
    onPickSafFolder: () -> Unit,
    onAddRootDownloadsRule: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val rules by controller.rules.collectAsState(initial = emptyList())
    val prefs by controller.syncPreferences.collectAsState(initial = SyncPreferences())
    val message by controller.message.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Backup Rules", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)

        message?.let { msg ->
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

        // Sync constraints summary card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Sync Constraints", style = MaterialTheme.typography.titleMedium)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Wi-Fi only")
                    Switch(
                        checked = prefs.networkConstraint == NetworkConstraint.WIFI_ONLY,
                        onCheckedChange = { wifiOnly ->
                            scope.launch {
                                controller.updateSyncPreferences(
                                    prefs.copy(
                                        networkConstraint = if (wifiOnly) NetworkConstraint.WIFI_ONLY else NetworkConstraint.WIFI_AND_MOBILE
                                    )
                                )
                            }
                        }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Require charging")
                    Switch(
                        checked = prefs.requireCharging,
                        onCheckedChange = { charging ->
                            scope.launch { controller.updateSyncPreferences(prefs.copy(requireCharging = charging)) }
                        }
                    )
                }
            }
        }

        rules.forEach { rule ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(rule.sourceLabel, style = MaterialTheme.typography.titleMedium)
                            Text("${rule.sourceType.name}: ${rule.sourceIdentifier}", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(
                            checked = rule.enabled,
                            onCheckedChange = { scope.launch { controller.toggleRuleEnabled(rule, it) } }
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Include videos")
                        Switch(
                            checked = rule.includeVideos,
                            onCheckedChange = { scope.launch { controller.toggleIncludeVideos(rule, it) } }
                        )
                    }
                    TextButton(onClick = { scope.launch { controller.deleteRule(rule.ruleId) } }) {
                        Text("Remove Rule")
                    }
                }
            }
        }

        Button(onClick = onPickSafFolder, modifier = Modifier.fillMaxWidth()) {
            Text("Add Folder via Storage Picker (SAF)")
        }
        if (controller.allowAllFilesAccess) {
            OutlinedButton(onClick = onAddRootDownloadsRule, modifier = Modifier.fillMaxWidth()) {
                Text("Add Root Downloads/ (FOSS All-Files Access)")
            }
        } else {
            Text(
                "Note: Root Downloads/ backup requires the FOSS build; Google Play builds back up Downloads subfolders via SAF.",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}
