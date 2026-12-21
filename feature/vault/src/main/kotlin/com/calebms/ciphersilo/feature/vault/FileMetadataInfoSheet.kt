package com.calebms.ciphersilo.feature.vault

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import java.text.DateFormat
import java.util.Date

/**
 * Shared metadata Info bottom sheet used by the Vault list menu, Photo Viewer, and Video Player.
 * Never exposes DEKs, Master Keys, or API credentials.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileMetadataInfoSheet(
    file: VaultFile,
    allFolders: List<VaultFolder>,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val folderPath = remember(allFolders, file.folderId) {
        resolveFolderPath(allFolders, file.folderId)
    }
    val formatter = remember {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
    }
    val createdLabel = remember(file.originalCreatedAtEpochMs) {
        if (file.originalCreatedAtEpochMs > 0L) formatter.format(Date(file.originalCreatedAtEpochMs)) else "Unknown"
    }
    val updatedLabel = remember(file.updatedAtEpochMs) {
        if (file.updatedAtEpochMs > 0L) formatter.format(Date(file.updatedAtEpochMs)) else "Unknown"
    }
    val hashPrefix = remember(file.contentHashHex) {
        if (file.contentHashHex.length > 16) "${file.contentHashHex.take(16)}…" else file.contentHashHex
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
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "File Details",
                style = MaterialTheme.typography.titleLarge
            )
            Text(
                text = file.displayName,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            MetadataRow(label = "Folder Path", value = folderPath)
            MetadataRow(label = "MIME Type", value = file.mimeType.ifBlank { "application/octet-stream" })
            MetadataRow(label = "Original Size", value = formatPlainBytes(file.plainSizeBytes))
            MetadataRow(label = "Encrypted Size", value = formatPlainBytes(file.encryptedSizeBytes))
            MetadataRow(label = "Created", value = createdLabel)
            MetadataRow(label = "Updated", value = updatedLabel)
            MetadataRow(label = "Status", value = file.presenceLabel())
            MetadataRow(label = "Content Hash", value = hashPrefix, monospace = true)

            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun MetadataRow(
    label: String,
    value: String,
    monospace: Boolean = false
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 16.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                fontFeatureSettings = "tnum"
            ),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}
