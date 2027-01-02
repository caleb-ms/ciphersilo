package com.calebms.ciphersilo.feature.vault

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.ViewList
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.calebms.ciphersilo.core.model.CloudThumbnailSource
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.TransferTask
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.coroutines.launch

/**
 * Pure JVM-testable visibility rule for the Vault reconciliation prompt banner.
 * Once dismissed, the banner stays hidden permanently until reset on fresh onboarding/restore.
 * It also hides automatically when there are zero unmatched `CLOUD_ONLY` files.
 */
fun shouldShowReconciliationBanner(
    isDismissed: Boolean,
    cloudOnlyCount: Int,
    isReconciling: Boolean
): Boolean = isReconciling || (!isDismissed && cloudOnlyCount > 0)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultScreen(
    controller: VaultBrowserController,
    onOpenLocalFile: (localUri: String) -> Unit,
    cloudThumbnailSource: CloudThumbnailSource? = null,
    loadCloudThumbnailsOnMobileData: Boolean = false,
    hasMediaPermission: Boolean = true,
    onRequestMediaPermissionAndScan: () -> Unit = {},
    canPickFolderToMatch: Boolean = false,
    savedReconciliationFolderCount: Int = 0,
    isScanBannerDismissed: Boolean = false,
    onDismissScanBanner: () -> Unit = {},
    onPickFolderToMatch: () -> Unit = {},
    onOpenPhotoViewer: (photos: List<VaultFile>, initialFileId: String) -> Unit = { _, _ -> },
    onOpenVideoPlayer: (file: VaultFile) -> Unit = {},
    onOpenAudioPlayer: (file: VaultFile) -> Unit = {},
    onOpenPdfViewer: (file: VaultFile) -> Unit = {},
    onOpenMarkdownViewer: (file: VaultFile) -> Unit = {},
    onOpenTextViewer: (file: VaultFile) -> Unit = {},
    onOpenWithExternalApp: (file: VaultFile) -> Unit = { file -> file.localUri?.let(onOpenLocalFile) },
    onShowSnackbar: (String) -> Unit = {},
    onShowUndoSnackbar: (message: String, actionLabel: String, onAction: () -> Unit) -> Unit = { msg, _, _ ->
        onShowSnackbar(msg)
    }
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val uiState by controller.state.collectAsState()
    val reconcileProgress by controller.reconcileProgress.collectAsState()
    val folders by controller.childFolders.collectAsState(initial = emptyList())
    val allFolders by controller.allFolders.collectAsState(initial = emptyList())
    val allFilesGlobal by controller.allFiles.collectAsState(initial = emptyList())
    val allFilesInFolder by controller.filesInCurrentFolder.collectAsState(initial = emptyList())
    val pendingUploads by controller.pendingUploadsInCurrentFolder.collectAsState(initial = emptyList())
    val cloudOnlyCountInFolder = remember(allFilesInFolder) {
        allFilesInFolder.count { it.localPresenceState == LocalPresenceState.CLOUD_ONLY }
    }
    val cloudOnlyCountGlobal = remember(allFilesGlobal) {
        allFilesGlobal.count { it.localPresenceState == LocalPresenceState.CLOUD_ONLY }
    }

    val searchResults = remember(allFilesGlobal, allFolders, uiState.searchQuery, uiState.activeFilter, uiState.isShowingSearchResults) {
        if (uiState.isShowingSearchResults) {
            filterGlobalVaultSearch(allFilesGlobal, allFolders, uiState.searchQuery, uiState.activeFilter)
        } else {
            VaultSearchResults(emptyList(), emptyList())
        }
    }

    val countSourceFiles = if (uiState.isShowingSearchResults) {
        remember(allFilesGlobal, uiState.searchQuery) {
            filterGlobalVaultSearch(allFilesGlobal, allFolders, uiState.searchQuery, VaultMediaFilter.ALL).files
        }
    } else {
        allFilesInFolder
    }

    val filterCounts = remember(countSourceFiles) {
        val counts = mutableMapOf(
            VaultMediaFilter.ALL to countSourceFiles.size,
            VaultMediaFilter.PHOTOS to 0,
            VaultMediaFilter.VIDEOS to 0,
            VaultMediaFilter.AUDIO to 0,
            VaultMediaFilter.FILES to 0
        )
        for (file in countSourceFiles) {
            val cat = classifyVaultFile(file)
            counts[cat] = (counts[cat] ?: 0) + 1
        }
        counts.toMap()
    }

    val visibleFolders = if (uiState.isShowingSearchResults) searchResults.folders else folders
    val visibleFiles = if (uiState.isShowingSearchResults) {
        searchResults.files
    } else {
        remember(allFilesInFolder, uiState.activeFilter) {
            allFilesInFolder.filter { uiState.activeFilter.matches(it) }
        }
    }
    val visiblePhotos = remember(visibleFiles) {
        visibleFiles.filter { classifyVaultFile(it) == VaultMediaFilter.PHOTOS }
    }
    val selectionSource = if (uiState.isShowingSearchResults) allFilesGlobal else allFilesInFolder
    val selectedFiles = remember(selectionSource, uiState.selectedFileIds) {
        selectionSource.filter { it.fileId in uiState.selectedFileIds }
    }
    val hasSelectedCloudOnly = remember(selectedFiles) {
        selectedFiles.any { it.localPresenceState == LocalPresenceState.CLOUD_ONLY }
    }

    var showCreateDialog by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<VaultFolder?>(null) }
    var renameText by remember { mutableStateOf("") }
    var moveTarget by remember { mutableStateOf<MoveTarget?>(null) }
    var infoSheetFile by remember { mutableStateOf<VaultFile?>(null) }
    var deleteFilesConfirmTargets by remember { mutableStateOf<List<VaultFile>?>(null) }
    var meteredDownloadConfirmTargets by remember { mutableStateOf<Pair<List<VaultFile>, Boolean>?>(null) }

    val triggerDownloadWithMeteredCheck: (List<VaultFile>, Boolean) -> Unit = { targets, fromSelection ->
        val totalBytes = targets.sumOf { it.plainSizeBytes }
        if (isMeteredNetwork(context) && totalBytes > 15L * 1024L * 1024L) {
            meteredDownloadConfirmTargets = targets to fromSelection
        } else {
            scope.launch {
                if (fromSelection) {
                    controller.downloadSelectedFiles()
                } else {
                    targets.firstOrNull()?.let { controller.downloadFile(it.fileId) }
                }
            }
        }
    }

    // BackHandler precedence: exit selection -> exit search -> navigate up -> default system back.
    BackHandler(enabled = uiState.isSelectionMode || uiState.isSearchActive || uiState.canNavigateUp) {
        when {
            uiState.isSelectionMode -> controller.clearSelection()
            uiState.isSearchActive -> controller.closeSearch()
            else -> controller.navigateUp()
        }
    }

    LaunchedEffect(controller) {
        controller.ensureMainRootResolved()
    }

    LaunchedEffect(uiState.message) {
        uiState.message?.let { msg ->
            onShowSnackbar(msg)
            controller.dismissMessage()
        }
    }

    LaunchedEffect(uiState.pendingUndoEvent) {
        uiState.pendingUndoEvent?.let { event ->
            controller.dismissUndoEvent()
            onShowUndoSnackbar(event.message, "Undo") {
                scope.launch { controller.undoMove(event.token) }
            }
        }
    }

    // Folder deletion warning dialog
    uiState.pendingDeletionWarning?.let { warning ->
        AlertDialog(
            onDismissRequest = { controller.dismissDeleteWarning() },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("Delete \"${warning.folderName}\"?") },
            text = {
                Text(
                    "This removes ${warning.nestedFolderCount} subfolder(s) and ${warning.fileCount} item(s) " +
                        "(${formatPlainBytes(warning.totalPlainSizeBytes)}) from your encrypted vault."
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    onClick = { scope.launch { controller.confirmDeleteFolder() } }
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { controller.dismissDeleteWarning() }) { Text("Cancel") }
            }
        )
    }

    // File(s) deletion confirmation dialog
    deleteFilesConfirmTargets?.let { targets ->
        val totalBytes = targets.sumOf { it.plainSizeBytes }
        val noun = if (targets.size == 1) "file" else "files"
        AlertDialog(
            onDismissRequest = { deleteFilesConfirmTargets = null },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("Delete ${targets.size} $noun?") },
            text = {
                Text(
                    "This permanently removes ${targets.size} encrypted $noun " +
                        "(${formatPlainBytes(totalBytes)}) from your vault. Local copies on your device are not affected."
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    onClick = {
                        val ids = targets.map { it.fileId }
                        deleteFilesConfirmTargets = null
                        scope.launch {
                            if (ids.size == 1) {
                                controller.deleteFile(ids.first())
                            } else {
                                controller.deleteSelectedFiles()
                            }
                        }
                    }
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { deleteFilesConfirmTargets = null }) { Text("Cancel") }
            }
        )
    }

    // New folder dialog
    if (showCreateDialog) {
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("New Folder") },
            text = {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = { newFolderName = it },
                    label = { Text("Folder name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().imePadding()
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

    // Rename folder dialog
    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("Rename Folder") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text("New name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().imePadding()
                )
            },
            confirmButton = {
                Button(onClick = {
                    val updated = renameText
                    renameTarget = null
                    scope.launch { controller.renameFolder(target.folderId, updated) }
                }) { Text("Rename") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("Cancel") }
            }
        )
    }

    // Move destination bottom sheet
    moveTarget?.let { target ->
        MoveDestinationSheet(
            target = target,
            allFolders = allFolders,
            onDismiss = { moveTarget = null },
            onSelectDestination = { destination ->
                moveTarget = null
                scope.launch {
                    when (target) {
                        is MoveTarget.Files -> controller.moveFilesWithUndo(
                            fileIds = target.fileIds,
                            targetFolderId = destination.folderId,
                            targetFolderName = destination.name
                        )
                        is MoveTarget.Folder -> controller.moveFolder(
                            folderId = target.folder.folderId,
                            newParentId = destination.folderId,
                            targetFolderName = destination.name
                        )
                    }
                }
            },
            onCreateFolder = { parentId, name ->
                controller.createFolderInParent(parentId, name)
            }
        )
    }

    // Shared metadata Info bottom sheet
    infoSheetFile?.let { file ->
        FileMetadataInfoSheet(
            file = file,
            allFolders = allFolders,
            onDismiss = { infoSheetFile = null }
        )
    }

    // Metered-network confirmation before downloading >15 MiB
    meteredDownloadConfirmTargets?.let { (targets, fromSelection) ->
        val totalBytes = targets.sumOf { it.plainSizeBytes }
        val noun = if (targets.size == 1) "file" else "files"
        AlertDialog(
            onDismissRequest = { meteredDownloadConfirmTargets = null },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("Download on mobile data?") },
            text = {
                Text(
                    "Downloading ${targets.size} $noun (${formatPlainBytes(totalBytes)}) " +
                        "will use mobile/metered data."
                )
            },
            confirmButton = {
                Button(onClick = {
                    meteredDownloadConfirmTargets = null
                    scope.launch {
                        if (fromSelection) {
                            controller.downloadSelectedFiles()
                        } else {
                            targets.firstOrNull()?.let { controller.downloadFile(it.fileId) }
                        }
                    }
                }) { Text("Download") }
            },
            dismissButton = {
                TextButton(onClick = { meteredDownloadConfirmTargets = null }) { Text("Cancel") }
            }
        )
    }

    val handleFileTap: (VaultFile) -> Unit = { file ->
        if (uiState.isSelectionMode) {
            controller.toggleSelectFile(file.fileId)
        } else {
            when (resolveVaultViewerRoute(file)) {
                VaultViewerRoute.PHOTO -> onOpenPhotoViewer(visiblePhotos, file.fileId)
                VaultViewerRoute.VIDEO -> onOpenVideoPlayer(file)
                VaultViewerRoute.AUDIO -> onOpenAudioPlayer(file)
                VaultViewerRoute.PDF -> onOpenPdfViewer(file)
                VaultViewerRoute.MARKDOWN -> onOpenMarkdownViewer(file)
                VaultViewerRoute.PLAIN_TEXT -> onOpenTextViewer(file)
                VaultViewerRoute.EXTERNAL -> onOpenWithExternalApp(file)
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Pinned top header / contextual selection bar
        if (uiState.isSelectionMode) {
            SelectionTopBar(
                selectedCount = uiState.selectedFileIds.size,
                showDownload = hasSelectedCloudOnly,
                onClose = { controller.clearSelection() },
                onSelectAllVisible = {
                    val visibleIds = visibleFiles.map { it.fileId }
                    if (visibleIds.isNotEmpty() && visibleIds.all { it in uiState.selectedFileIds }) {
                        controller.clearSelection()
                    } else {
                        controller.selectAll(visibleIds)
                    }
                },
                onMove = {
                    val commonFolder = selectedFiles.map { it.folderId }.distinct().singleOrNull()
                    moveTarget = MoveTarget.Files(
                        fileIds = uiState.selectedFileIds.toList(),
                        commonCurrentFolderId = commonFolder
                    )
                },
                onDownload = { triggerDownloadWithMeteredCheck(selectedFiles, true) },
                onDelete = { deleteFilesConfirmTargets = selectedFiles }
            )
        } else if (uiState.isSearchActive) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(top = 10.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                IconButton(onClick = { controller.closeSearch() }) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Close search")
                }
                OutlinedTextField(
                    value = uiState.searchQuery,
                    onValueChange = { controller.updateSearchQuery(it) },
                    placeholder = { Text("Search all folders & files…") },
                    singleLine = true,
                    trailingIcon = {
                        if (uiState.searchQuery.isNotEmpty()) {
                            IconButton(onClick = { controller.updateSearchQuery("") }) {
                                Icon(Icons.Rounded.Close, contentDescription = "Clear search")
                            }
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f)
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(top = 14.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (uiState.canNavigateUp) {
                    IconButton(onClick = { controller.navigateUp() }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Go up")
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        uiState.currentFolderName,
                        style = MaterialTheme.typography.headlineMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (uiState.breadcrumbs.size > 1) {
                        Text(
                            uiState.breadcrumbs.joinToString(" / ") { it.second },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                IconButton(onClick = { controller.openSearch() }) {
                    Icon(Icons.Rounded.Search, contentDescription = "Search vault")
                }
                IconButton(onClick = { controller.toggleViewMode() }) {
                    Icon(
                        imageVector = if (uiState.viewMode == VaultViewMode.LIST) Icons.Rounded.GridView else Icons.Rounded.ViewList,
                        contentDescription = if (uiState.viewMode == VaultViewMode.LIST) "Switch to grid" else "Switch to list"
                    )
                }
                FilledTonalIconButton(onClick = { showCreateDialog = true }) {
                    Icon(Icons.Rounded.CreateNewFolder, contentDescription = "Create folder")
                }
            }
        }

        // Single-row horizontally scrollable filter chips
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(items = VaultMediaFilter.entries, key = { it.name }) { filter ->
                val count = filterCounts[filter] ?: 0
                val selected = uiState.activeFilter == filter
                val labelText = if (count > 0) "${filter.label} ($count)" else filter.label
                FilterChip(
                    selected = selected,
                    onClick = {
                        val matchingIds = countSourceFiles
                            .filter { filter.matches(it) }
                            .map { it.fileId }
                            .toSet()
                        controller.setFilter(filter, matchingIds)
                    },
                    label = { Text(labelText) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                )
            }
        }

        if (shouldShowReconciliationBanner(
                isDismissed = isScanBannerDismissed,
                cloudOnlyCount = maxOf(cloudOnlyCountInFolder, cloudOnlyCountGlobal),
                isReconciling = reconcileProgress != null
            )
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (reconcileProgress != null) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.PhoneAndroid,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = reconcileProgress ?: if (!hasMediaPermission) {
                                    "Allow media access to match files already on this phone."
                                } else {
                                    "Already have these files on this phone?"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2
                            )
                            if (reconcileProgress == null && savedReconciliationFolderCount > 0) {
                                Text(
                                    text = "Matched folders ($savedReconciliationFolderCount)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        if (reconcileProgress == null) {
                            IconButton(
                                onClick = onDismissScanBanner,
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    Icons.Rounded.Close,
                                    contentDescription = "Dismiss",
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                    if (reconcileProgress == null) {
                        val showFolderPicker = canPickFolderToMatch && cloudOnlyCountGlobal > 0
                        if (showFolderPicker) {
                            Text(
                                text = "Select Documents or a Downloads subfolder to match existing PDFs, docs, and audio locally (read-only, no uploads).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(end = 6.dp)
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = {
                                    if (!hasMediaPermission) {
                                        onRequestMediaPermissionAndScan()
                                    } else {
                                        scope.launch { controller.scanDeviceForLocalBackups() }
                                    }
                                }
                            ) {
                                Text("Scan Device")
                            }
                            if (showFolderPicker) {
                                TextButton(onClick = onPickFolderToMatch) {
                                    Text("Pick folder to match files")
                                }
                            }
                        }
                    }
                }
            }
        }

        PullToRefreshBox(
            isRefreshing = uiState.isRefreshing,
            onRefresh = { scope.launch { controller.refreshFromBucket() } },
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (uiState.isShowingSearchResults) {
                VaultListContent(
                    folders = visibleFolders,
                    files = visibleFiles,
                    totalFilesInFolder = countSourceFiles.size,
                    activeFilter = uiState.activeFilter,
                    currentFolderName = "search results",
                    pendingUploads = emptyList(),
                    selectedFileIds = uiState.selectedFileIds,
                    isSelectionMode = uiState.isSelectionMode,
                    allFoldersForPaths = allFolders,
                    showLocationSubtitle = true,
                    onOpenFolder = { controller.openFolderFromSearch(it, allFolders) },
                    onMoveFolder = { moveTarget = MoveTarget.Folder(it) },
                    onRenameFolder = {
                        renameText = it.name
                        renameTarget = it
                    },
                    onDeleteFolder = { scope.launch { controller.requestDeleteFolder(it.folderId) } },
                    onFileClick = handleFileTap,
                    onFileLongPress = { controller.toggleSelectFile(it.fileId) },
                    cloudThumbnailSource = cloudThumbnailSource,
                    loadCloudThumbnailsOnMobileData = loadCloudThumbnailsOnMobileData,
                    onOpenWithExternalApp = onOpenWithExternalApp,
                    onDownloadFile = { file -> triggerDownloadWithMeteredCheck(listOf(file), false) },
                    onMoveFile = { file ->
                        moveTarget = MoveTarget.Files(listOf(file.fileId), file.folderId)
                    },
                    onInfoFile = { infoSheetFile = it },
                    onDeleteFile = { deleteFilesConfirmTargets = listOf(it) },
                    onShowAllItems = { controller.setFilter(VaultMediaFilter.ALL) }
                )
            } else if (uiState.viewMode == VaultViewMode.GRID) {
                VaultGridContent(
                    folders = folders,
                    files = visibleFiles,
                    totalFilesInFolder = allFilesInFolder.size,
                    activeFilter = uiState.activeFilter,
                    currentFolderName = uiState.currentFolderName,
                    pendingUploads = pendingUploads,
                    selectedFileIds = uiState.selectedFileIds,
                    isSelectionMode = uiState.isSelectionMode,
                    onOpenFolder = { controller.openFolder(it) },
                    onMoveFolder = { moveTarget = MoveTarget.Folder(it) },
                    onRenameFolder = {
                        renameText = it.name
                        renameTarget = it
                    },
                    onDeleteFolder = { scope.launch { controller.requestDeleteFolder(it.folderId) } },
                    onFileClick = handleFileTap,
                    onFileLongPress = { controller.toggleSelectFile(it.fileId) },
                    cloudThumbnailSource = cloudThumbnailSource,
                    loadCloudThumbnailsOnMobileData = loadCloudThumbnailsOnMobileData,
                    onShowAllItems = { controller.setFilter(VaultMediaFilter.ALL) }
                )
            } else {
                VaultListContent(
                    folders = folders,
                    files = visibleFiles,
                    totalFilesInFolder = allFilesInFolder.size,
                    activeFilter = uiState.activeFilter,
                    currentFolderName = uiState.currentFolderName,
                    pendingUploads = pendingUploads,
                    selectedFileIds = uiState.selectedFileIds,
                    isSelectionMode = uiState.isSelectionMode,
                    onOpenFolder = { controller.openFolder(it) },
                    onMoveFolder = { moveTarget = MoveTarget.Folder(it) },
                    onRenameFolder = {
                        renameText = it.name
                        renameTarget = it
                    },
                    onDeleteFolder = { scope.launch { controller.requestDeleteFolder(it.folderId) } },
                    onFileClick = handleFileTap,
                    onFileLongPress = { controller.toggleSelectFile(it.fileId) },
                    cloudThumbnailSource = cloudThumbnailSource,
                    loadCloudThumbnailsOnMobileData = loadCloudThumbnailsOnMobileData,
                    onOpenWithExternalApp = onOpenWithExternalApp,
                    onDownloadFile = { file -> triggerDownloadWithMeteredCheck(listOf(file), false) },
                    onMoveFile = { file ->
                        moveTarget = MoveTarget.Files(listOf(file.fileId), file.folderId)
                    },
                    onInfoFile = { infoSheetFile = it },
                    onDeleteFile = { deleteFilesConfirmTargets = listOf(it) },
                    onShowAllItems = { controller.setFilter(VaultMediaFilter.ALL) }
                )
            }
        }
    }
}

@Composable
private fun SelectionTopBar(
    selectedCount: Int,
    showDownload: Boolean,
    onClose: () -> Unit,
    onSelectAllVisible: () -> Unit,
    onMove: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(top = 10.dp, bottom = 4.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.primaryContainer
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose) {
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = "Exit selection",
                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
            Text(
                text = "$selectedCount selected",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onSelectAllVisible) {
                Icon(
                    Icons.Rounded.SelectAll,
                    contentDescription = "Select all visible",
                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
            IconButton(onClick = onMove) {
                Icon(
                    Icons.AutoMirrored.Rounded.DriveFileMove,
                    contentDescription = "Move selected",
                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
            if (showDownload) {
                IconButton(onClick = onDownload) {
                    Icon(
                        Icons.Rounded.Download,
                        contentDescription = "Download selected",
                        tint = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }
            IconButton(onClick = onDelete) {
                Icon(
                    Icons.Rounded.Delete,
                    contentDescription = "Delete selected",
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun VaultGridContent(
    folders: List<VaultFolder>,
    files: List<VaultFile>,
    totalFilesInFolder: Int,
    activeFilter: VaultMediaFilter,
    currentFolderName: String,
    pendingUploads: List<TransferTask>,
    selectedFileIds: Set<String>,
    isSelectionMode: Boolean,
    onOpenFolder: (VaultFolder) -> Unit,
    onMoveFolder: (VaultFolder) -> Unit,
    onRenameFolder: (VaultFolder) -> Unit,
    onDeleteFolder: (VaultFolder) -> Unit,
    onFileClick: (VaultFile) -> Unit,
    onFileLongPress: (VaultFile) -> Unit,
    cloudThumbnailSource: CloudThumbnailSource?,
    loadCloudThumbnailsOnMobileData: Boolean,
    onShowAllItems: () -> Unit
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (folders.isNotEmpty()) {
            gridItems(
                items = folders,
                key = { "g-folder-${it.folderId}" },
                span = { GridItemSpan(maxLineSpan) }
            ) { folder ->
                FolderRowCard(
                    folder = folder,
                    onClick = { onOpenFolder(folder) },
                    onMove = { onMoveFolder(folder) },
                    onRename = { onRenameFolder(folder) },
                    onDelete = { onDeleteFolder(folder) }
                )
            }
            item(key = "g-folder-spacer", span = { GridItemSpan(maxLineSpan) }) {
                Spacer(Modifier.height(2.dp))
            }
        }

        if (files.isNotEmpty()) {
            gridItems(
                items = files,
                key = { "g-file-${it.fileId}" }
            ) { file ->
                VaultGridTile(
                    file = file,
                    isSelected = file.fileId in selectedFileIds,
                    isSelectionMode = isSelectionMode,
                    cloudThumbnailSource = cloudThumbnailSource,
                    loadCloudThumbnailsOnMobileData = loadCloudThumbnailsOnMobileData,
                    onClick = { onFileClick(file) },
                    onLongPress = { onFileLongPress(file) }
                )
            }
        } else if (activeFilter != VaultMediaFilter.ALL && totalFilesInFolder > 0) {
            item(key = "g-empty-filtered", span = { GridItemSpan(maxLineSpan) }) {
                FilteredEmptyCard(
                    filter = activeFilter,
                    folderName = currentFolderName,
                    onShowAll = onShowAllItems
                )
            }
        }

        if (pendingUploads.isNotEmpty()) {
            item(key = "g-pending-header", span = { GridItemSpan(maxLineSpan) }) {
                PendingUploadsHeader(count = pendingUploads.size)
            }
            gridItems(
                items = pendingUploads.take(20),
                key = { "g-pending-${it.taskId}" },
                span = { GridItemSpan(maxLineSpan) }
            ) { task ->
                PendingUploadCard(task = task)
            }
        }

        if (folders.isEmpty() && totalFilesInFolder == 0 && pendingUploads.isEmpty()) {
            item(key = "g-empty-state", span = { GridItemSpan(maxLineSpan) }) {
                EmptyFolderCard()
            }
        }

        item(key = "g-bottom-space", span = { GridItemSpan(maxLineSpan) }) {
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun VaultListContent(
    folders: List<VaultFolder>,
    files: List<VaultFile>,
    totalFilesInFolder: Int,
    activeFilter: VaultMediaFilter,
    currentFolderName: String,
    pendingUploads: List<TransferTask>,
    selectedFileIds: Set<String>,
    isSelectionMode: Boolean,
    allFoldersForPaths: List<VaultFolder> = emptyList(),
    showLocationSubtitle: Boolean = false,
    onOpenFolder: (VaultFolder) -> Unit,
    onMoveFolder: (VaultFolder) -> Unit,
    onRenameFolder: (VaultFolder) -> Unit,
    onDeleteFolder: (VaultFolder) -> Unit,
    onFileClick: (VaultFile) -> Unit,
    onFileLongPress: (VaultFile) -> Unit,
    cloudThumbnailSource: CloudThumbnailSource?,
    loadCloudThumbnailsOnMobileData: Boolean,
    onOpenWithExternalApp: (VaultFile) -> Unit,
    onDownloadFile: (VaultFile) -> Unit,
    onMoveFile: (VaultFile) -> Unit,
    onInfoFile: (VaultFile) -> Unit,
    onDeleteFile: (VaultFile) -> Unit,
    onShowAllItems: () -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(items = folders, key = { "folder-${it.folderId}" }) { folder ->
            val parentLocation = if (showLocationSubtitle && folder.parentId != null) {
                "In ${resolveFolderPath(allFoldersForPaths, folder.parentId!!).replace(" / ", " › ")}"
            } else null
            FolderRowCard(
                folder = folder,
                locationSubtitle = parentLocation,
                onClick = { onOpenFolder(folder) },
                onMove = { onMoveFolder(folder) },
                onRename = { onRenameFolder(folder) },
                onDelete = { onDeleteFolder(folder) }
            )
        }

        if (files.isNotEmpty()) {
            items(items = files, key = { "file-${it.fileId}" }) { file ->
                val locationSubtitle = if (showLocationSubtitle) {
                    "In ${resolveFolderPath(allFoldersForPaths, file.folderId).replace(" / ", " › ")}"
                } else null
                VaultListFileCard(
                    file = file,
                    isSelected = file.fileId in selectedFileIds,
                    isSelectionMode = isSelectionMode,
                    locationSubtitle = locationSubtitle,
                    cloudThumbnailSource = cloudThumbnailSource,
                    loadCloudThumbnailsOnMobileData = loadCloudThumbnailsOnMobileData,
                    onClick = { onFileClick(file) },
                    onLongPress = { onFileLongPress(file) },
                    onOpenWithExternalApp = { onOpenWithExternalApp(file) },
                    onDownloadFile = { onDownloadFile(file) },
                    onMoveFile = { onMoveFile(file) },
                    onInfoFile = { onInfoFile(file) },
                    onDeleteFile = { onDeleteFile(file) }
                )
            }
        } else if (activeFilter != VaultMediaFilter.ALL && totalFilesInFolder > 0) {
            item(key = "empty-filtered") {
                FilteredEmptyCard(
                    filter = activeFilter,
                    folderName = currentFolderName,
                    onShowAll = onShowAllItems
                )
            }
        }

        if (pendingUploads.isNotEmpty()) {
            item(key = "pending-header") {
                PendingUploadsHeader(count = pendingUploads.size)
            }
            items(items = pendingUploads.take(20), key = { "pending-${it.taskId}" }) { task ->
                PendingUploadCard(task = task)
            }
        }

        if (folders.isEmpty() && totalFilesInFolder == 0 && pendingUploads.isEmpty()) {
            item(key = "empty-state") {
                if (showLocationSubtitle) {
                    Text(
                        text = "No matching folders or files found.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp)
                    )
                } else {
                    EmptyFolderCard()
                }
            }
        }

        item(key = "bottom-space") {
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun FolderRowCard(
    folder: VaultFolder,
    locationSubtitle: String? = null,
    onClick: () -> Unit,
    onMove: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(22.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = folder.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                locationSubtitle?.let { loc ->
                    Text(
                        text = loc,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (!folder.isMainRoot) {
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = "Folder actions")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Move to…") },
                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.DriveFileMove, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onMove()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Rename") },
                            leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onRename()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Delete") },
                            leadingIcon = { Icon(Icons.Rounded.Delete, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onDelete()
                            }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VaultGridTile(
    file: VaultFile,
    isSelected: Boolean,
    isSelectionMode: Boolean,
    cloudThumbnailSource: CloudThumbnailSource?,
    loadCloudThumbnailsOnMobileData: Boolean,
    onClick: () -> Unit,
    onLongPress: () -> Unit
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val imageLoader = remember(context, cloudThumbnailSource) {
        VaultImageLoaderHolder.get(context, cloudThumbnailSource)
    }
    val category = remember(file.mimeType, file.displayName) { classifyVaultFile(file) }
    val isMedia = category == VaultMediaFilter.PHOTOS || category == VaultMediaFilter.VIDEOS
    val canShowLocalThumb = file.localPresenceState == LocalPresenceState.LOCAL_AND_BACKED_UP &&
        !file.localUri.isNullOrBlank() &&
        isMedia
    val allowCloudThumb = isMedia &&
        file.hasThumbnail &&
        cloudThumbnailSource != null &&
        (!isMeteredNetwork(context) || loadCloudThumbnailsOnMobileData)
    var localThumbFailed by remember(file.fileId, file.localUri) { mutableStateOf(false) }
    var cloudThumbFailed by remember(file.fileId, file.blobId) { mutableStateOf(false) }
    val showLocalThumb = canShowLocalThumb && !localThumbFailed
    val showCloudThumb = !showLocalThumb && allowCloudThumb && !cloudThumbFailed

    val shape = RoundedCornerShape(12.dp)
    val borderColor = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    val borderWidth = if (isSelected) 2.dp else 1.dp

    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(borderWidth, borderColor, shape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongPress()
                }
            )
    ) {
        if (showLocalThumb) {
            val request = remember(file.localUri) {
                ImageRequest.Builder(context)
                    .data(file.localUri)
                    .size(320)
                    .crossfade(true)
                    .build()
            }
            AsyncImage(
                model = request,
                imageLoader = imageLoader,
                contentDescription = file.displayName,
                contentScale = ContentScale.Crop,
                onError = { localThumbFailed = true },
                modifier = Modifier.fillMaxSize()
            )
        } else if (showCloudThumb) {
            val request = remember(file.blobId) {
                ImageRequest.Builder(context)
                    .data(CloudThumbRequest(file))
                    .size(256)
                    .crossfade(true)
                    .build()
            }
            AsyncImage(
                model = request,
                imageLoader = imageLoader,
                contentDescription = file.displayName,
                contentScale = ContentScale.Crop,
                onError = { cloudThumbFailed = true },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            // Phase A placeholder (no thumbnail yet, cellular data-saver ON, or non-media file).
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = vaultFileIcon(file.mimeType, file.displayName),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(32.dp)
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f))
                        )
                    )
                    .padding(horizontal = 6.dp, vertical = 5.dp)
            ) {
                Text(
                    text = file.displayName,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis
                )
            }
        }

        // Video play badge (bottom-left)
        if (category == VaultMediaFilter.VIDEOS && !isSelectionMode) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp),
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.58f)
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = "Video",
                    tint = Color.White,
                    modifier = Modifier
                        .padding(3.dp)
                        .size(16.dp)
                )
            }
        }

        // Top-right presence badge or selection checkmark overlay
        if (isSelectionMode) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f) else Color.Transparent
                    )
            )
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.35f)
                    )
                    .border(1.5.dp, Color.White, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                AnimatedVisibility(
                    visible = isSelected,
                    enter = scaleIn() + fadeIn(),
                    exit = scaleOut() + fadeOut()
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = "Selected",
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
        } else {
            val isLocal = file.localPresenceState == LocalPresenceState.LOCAL_AND_BACKED_UP
            Surface(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp),
                shape = CircleShape,
                color = if (isLocal) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f)
                } else {
                    Color.Black.copy(alpha = 0.55f)
                }
            ) {
                Icon(
                    imageVector = if (isLocal) Icons.Rounded.CheckCircle else Icons.Rounded.CloudDone,
                    contentDescription = if (isLocal) "Saved locally" else "Cloud only",
                    tint = if (isLocal) MaterialTheme.colorScheme.primary else Color.White,
                    modifier = Modifier
                        .padding(3.dp)
                        .size(14.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VaultListFileCard(
    file: VaultFile,
    isSelected: Boolean,
    isSelectionMode: Boolean,
    locationSubtitle: String? = null,
    cloudThumbnailSource: CloudThumbnailSource?,
    loadCloudThumbnailsOnMobileData: Boolean,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    onOpenWithExternalApp: () -> Unit,
    onDownloadFile: () -> Unit,
    onMoveFile: () -> Unit,
    onInfoFile: () -> Unit,
    onDeleteFile: () -> Unit
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val imageLoader = remember(context, cloudThumbnailSource) {
        VaultImageLoaderHolder.get(context, cloudThumbnailSource)
    }
    val category = remember(file.mimeType, file.displayName) { classifyVaultFile(file) }
    val isMedia = category == VaultMediaFilter.PHOTOS || category == VaultMediaFilter.VIDEOS
    val canShowLocalThumb = file.localPresenceState == LocalPresenceState.LOCAL_AND_BACKED_UP &&
        !file.localUri.isNullOrBlank() &&
        isMedia
    val allowCloudThumb = isMedia &&
        file.hasThumbnail &&
        cloudThumbnailSource != null &&
        (!isMeteredNetwork(context) || loadCloudThumbnailsOnMobileData)
    var localThumbFailed by remember(file.fileId, file.localUri) { mutableStateOf(false) }
    var cloudThumbFailed by remember(file.fileId, file.blobId) { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }

    val (pillBg, pillFg, pillText) = when (file.localPresenceState) {
        LocalPresenceState.LOCAL_AND_BACKED_UP -> Triple(
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
            "Saved locally"
        )
        LocalPresenceState.CLOUD_ONLY -> Triple(
            MaterialTheme.colorScheme.surfaceContainerHighest,
            MaterialTheme.colorScheme.onSurfaceVariant,
            "Cloud only"
        )
        LocalPresenceState.PENDING_UPLOAD -> Triple(
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
            "Pending"
        )
        LocalPresenceState.CONFLICT -> Triple(
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            "Conflict"
        )
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongPress()
                }
            ),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.surfaceContainer
            }
        ),
        border = BorderStroke(
            width = if (isSelected) 1.5.dp else 1.dp,
            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center
            ) {
                if (canShowLocalThumb && !localThumbFailed) {
                    val request = remember(file.localUri) {
                        ImageRequest.Builder(context)
                            .data(file.localUri)
                            .size(160)
                            .crossfade(true)
                            .build()
                    }
                    AsyncImage(
                        model = request,
                        imageLoader = imageLoader,
                        contentDescription = file.displayName,
                        contentScale = ContentScale.Crop,
                        onError = { localThumbFailed = true },
                        modifier = Modifier.fillMaxSize()
                    )
                } else if (allowCloudThumb && !cloudThumbFailed) {
                    val request = remember(file.blobId) {
                        ImageRequest.Builder(context)
                            .data(CloudThumbRequest(file))
                            .size(160)
                            .crossfade(true)
                            .build()
                    }
                    AsyncImage(
                        model = request,
                        imageLoader = imageLoader,
                        contentDescription = file.displayName,
                        contentScale = ContentScale.Crop,
                        onError = { cloudThumbFailed = true },
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = vaultFileIcon(file.mimeType, file.displayName),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                }
                if (isSelected) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.72f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Rounded.Check,
                            contentDescription = "Selected",
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = file.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = formatPlainBytes(file.plainSizeBytes),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = pillBg
                    ) {
                        Text(
                            text = pillText,
                            style = MaterialTheme.typography.labelSmall,
                            color = pillFg,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp)
                        )
                    }
                }
                locationSubtitle?.let { loc ->
                    Text(
                        text = loc,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (!isSelectionMode) {
                if (file.shouldShowDownloadButton()) {
                    IconButton(onClick = onDownloadFile) {
                        Icon(
                            Icons.Rounded.Download,
                            contentDescription = "Download from cloud",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = "File actions")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Move to…") },
                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.DriveFileMove, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onMoveFile()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Info") },
                            leadingIcon = { Icon(Icons.Rounded.Info, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onInfoFile()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Open with…") },
                            leadingIcon = { Icon(Icons.Rounded.OpenInNew, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onOpenWithExternalApp()
                            }
                        )
                        if (file.shouldShowDownloadButton()) {
                            DropdownMenuItem(
                                text = { Text("Download") },
                                leadingIcon = { Icon(Icons.Rounded.Download, contentDescription = null) },
                                onClick = {
                                    menuOpen = false
                                    onDownloadFile()
                                }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Delete") },
                            leadingIcon = { Icon(Icons.Rounded.Delete, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onDeleteFile()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FilteredEmptyCard(
    filter: VaultMediaFilter,
    folderName: String,
    onShowAll: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "No ${filter.label.lowercase()} in $folderName",
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center
            )
            OutlinedButton(onClick = onShowAll) {
                Text("Show all items")
            }
        }
    }
}

@Composable
private fun PendingUploadsHeader(count: Int) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.padding(top = 6.dp)
    ) {
        Icon(
            Icons.Rounded.CloudQueue,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.size(16.dp)
        )
        Text(
            "Uploading / Pending ($count)",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun PendingUploadCard(task: TransferTask) {
    val label = task.displayName
        .ifBlank { task.localUri.substringAfterLast('/').substringAfterLast(':') }
        .ifBlank { "Pending upload" }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                vaultFileIcon(task.mimeType, label),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.size(18.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis
                )
                Text(
                    text = "${formatPlainBytes(task.totalBytes)} • Uploading / Pending",
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.tertiary
                )
            }
        }
    }
}

@Composable
private fun EmptyFolderCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(26.dp)
                )
            }
            Text("No files here yet", style = MaterialTheme.typography.titleMedium)
            Text(
                "Pull down to refresh from your bucket or wait for uploads to finish.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

internal fun vaultFileIcon(mimeType: String, name: String): ImageVector = when (classifyMedia(mimeType, name)) {
    VaultMediaFilter.PHOTOS -> Icons.Rounded.Image
    VaultMediaFilter.VIDEOS -> Icons.Rounded.Videocam
    VaultMediaFilter.AUDIO -> Icons.Rounded.AudioFile
    VaultMediaFilter.FILES, VaultMediaFilter.ALL -> Icons.Rounded.Description
}

internal fun formatPlainBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "%.1f KiB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return "%.1f MiB".format(mb)
    return "%.2f GiB".format(mb / 1024.0)
}
