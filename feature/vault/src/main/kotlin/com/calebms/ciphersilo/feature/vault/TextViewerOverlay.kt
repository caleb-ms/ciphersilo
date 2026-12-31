package com.calebms.ciphersilo.feature.vault

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.automirrored.rounded.WrapText
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.MediaPreviewSource
import com.calebms.ciphersilo.core.model.PreviewLoadState
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun TextViewerOverlay(
    file: VaultFile,
    allFolders: List<VaultFolder>,
    previewSource: MediaPreviewSource,
    flagSecureEnabled: Boolean,
    darkTheme: Boolean,
    restoreLightSystemBars: Boolean,
    onClose: () -> Unit,
    onOpenWithExternalApp: (file: VaultFile, readyUriString: String?) -> Unit,
    onDownloadFile: (VaultFile) -> Unit,
    onMoveFileToFolder: (fileId: String, targetFolder: VaultFolder) -> Unit,
    onCreateFolder: suspend (parentId: String, name: String) -> CipherSiloResult<VaultFolder>,
    onDeleteFile: (VaultFile) -> Unit
) {
    BackHandler(onBack = onClose)
    MediaViewerWindowEffects(
        flagSecureEnabled = flagSecureEnabled,
        restoreLightSystemBars = restoreLightSystemBars,
        darkSystemBars = darkTheme
    )

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hasLocalCopy = file.localPresenceState == LocalPresenceState.LOCAL_AND_BACKED_UP &&
        !file.localUri.isNullOrBlank()
    val folderPath = remember(allFolders, file.folderId) {
        resolveFolderPath(allFolders, file.folderId).replace(" / ", " › ")
    }

    var resolvedUri by remember(file.fileId, file.localUri) {
        mutableStateOf<String?>(if (hasLocalCopy) file.localUri else null)
    }
    var previewState by remember(file.fileId) { mutableStateOf<PreviewLoadState>(PreviewLoadState.Idle) }
    var previewJob by remember(file.fileId) { mutableStateOf<Job?>(null) }
    var showMeteredConfirm by remember(file.fileId) { mutableStateOf(false) }

    var loadOutcome by remember(file.fileId) { mutableStateOf<TextLoadOutcome?>(null) }
    var activeDocument by remember(file.fileId) { mutableStateOf<LoadedTextDocument?>(null) }
    var isReading by remember(file.fileId) { mutableStateOf(false) }
    var wrapLines by remember(file.fileId) { mutableStateOf(true) }
    var useMonospace by remember(file.fileId) {
        mutableStateOf(isCodeLikeTextFile(file.mimeType, file.displayName))
    }
    var handedOffToExternal by remember(file.fileId) { mutableStateOf(false) }
    var reloadTrigger by remember(file.fileId) { mutableIntStateOf(0) }

    var menuOpen by remember { mutableStateOf(false) }
    var showInfoSheet by remember { mutableStateOf(false) }
    var showMoveSheet by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    val startDecrypt: () -> Unit = {
        previewJob?.cancel()
        loadOutcome = null
        activeDocument = null
        previewJob = scope.launch {
            previewSource.loadPreview(file).collect { state ->
                previewState = state
                if (state is PreviewLoadState.Ready) {
                    resolvedUri = state.localFileUri
                }
            }
        }
    }

    LaunchedEffect(file.fileId, file.localUri, reloadTrigger) {
        if (hasLocalCopy) {
            resolvedUri = file.localUri
            previewState = PreviewLoadState.Idle
            return@LaunchedEffect
        }
        val cached = previewSource.getCachedPreviewUri(file.fileId)
        if (cached != null) {
            resolvedUri = cached
            previewState = PreviewLoadState.Ready(cached)
            return@LaunchedEffect
        }
        if (isMeteredNetwork(context) && file.plainSizeBytes > METERED_DOCUMENT_CONFIRM_BYTES) {
            showMeteredConfirm = true
        } else {
            startDecrypt()
        }
    }

    LaunchedEffect(resolvedUri, reloadTrigger) {
        val uri = resolvedUri ?: return@LaunchedEffect
        isReading = true
        val outcome = withContext(Dispatchers.IO) {
            val stream = openInputStreamForUri(context, uri)
                ?: return@withContext TextLoadOutcome.Error("Unable to open this text file.")
            val knownLen = queryFileLengthForUri(context, uri, file.plainSizeBytes)
            stream.use { input ->
                loadTextDocumentFromStream(input, knownSizeBytes = knownLen)
            }
        }
        isReading = false
        loadOutcome = outcome
        activeDocument = when (outcome) {
            is TextLoadOutcome.Loaded -> outcome.document
            is TextLoadOutcome.TooLarge -> null
            is TextLoadOutcome.Error -> null
        }
    }

    DisposableEffect(file.fileId) {
        onDispose {
            previewJob?.cancel()
            if (!hasLocalCopy && !handedOffToExternal) {
                previewSource.clearPreview(file.fileId)
            }
        }
    }

    val openExternal: () -> Unit = {
        handedOffToExternal = true
        onOpenWithExternalApp(file, resolvedUri)
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onClose) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = file.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "$folderPath • ${formatPlainBytes(file.plainSizeBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (activeDocument != null) {
                    IconButton(onClick = { wrapLines = !wrapLines }) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.WrapText,
                            contentDescription = if (wrapLines) "Disable line wrap" else "Enable line wrap",
                            tint = if (wrapLines) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = { useMonospace = !useMonospace }) {
                        Icon(
                            imageVector = Icons.Rounded.Code,
                            contentDescription = if (useMonospace) "Use proportional font" else "Use monospace font",
                            tint = if (useMonospace) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                IconButton(onClick = openExternal) {
                    Icon(Icons.Rounded.OpenInNew, contentDescription = "Open with…")
                }
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = "More actions")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Open with…") },
                            leadingIcon = { Icon(Icons.Rounded.OpenInNew, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                openExternal()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Info") },
                            leadingIcon = { Icon(Icons.Rounded.Info, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                showInfoSheet = true
                            }
                        )
                        if (file.localPresenceState == LocalPresenceState.CLOUD_ONLY) {
                            DropdownMenuItem(
                                text = { Text("Download") },
                                leadingIcon = { Icon(Icons.Rounded.Download, contentDescription = null) },
                                onClick = {
                                    menuOpen = false
                                    onDownloadFile(file)
                                }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Move to…") },
                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.DriveFileMove, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                showMoveSheet = true
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Delete") },
                            leadingIcon = { Icon(Icons.Rounded.Delete, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                showDeleteConfirm = true
                            }
                        )
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    previewState is PreviewLoadState.Loading -> {
                        val loading = previewState as PreviewLoadState.Loading
                        DocumentDecryptionLoadingView(
                            displayName = file.displayName,
                            bytesDecrypted = loading.bytesDecrypted,
                            totalBytes = loading.totalBytes
                        )
                    }
                    previewState is PreviewLoadState.Error && resolvedUri == null -> {
                        val err = previewState as PreviewLoadState.Error
                        DocumentErrorView(
                            title = if (err.isInsufficientStorage) "Not enough storage" else "Unable to decrypt file",
                            message = err.message,
                            onRetry = { startDecrypt() }
                        )
                    }
                    isReading -> {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(modifier = Modifier.size(36.dp))
                        }
                    }
                    loadOutcome is TextLoadOutcome.Error -> {
                        val err = loadOutcome as TextLoadOutcome.Error
                        DocumentErrorView(
                            title = "Unable to open text file",
                            message = err.message,
                            onOpenWith = openExternal,
                            onRetry = { reloadTrigger++ }
                        )
                    }
                    loadOutcome is TextLoadOutcome.TooLarge && activeDocument == null -> {
                        val tooLarge = loadOutcome as TextLoadOutcome.TooLarge
                        DocumentLargeFileGate(
                            displayName = file.displayName,
                            totalBytes = tooLarge.totalBytes,
                            onPreviewTruncated = { activeDocument = tooLarge.truncatedPreview },
                            onOpenWith = openExternal
                        )
                    }
                    activeDocument != null -> {
                        val doc = activeDocument!!
                        Column(modifier = Modifier.fillMaxSize()) {
                            if (doc.isTruncated) {
                                DocumentNoticeBanner(
                                    text = "Showing first ${formatPlainBytes(TRUNCATED_PREVIEW_BYTES.toLong())} of ${formatPlainBytes(doc.totalBytes)}.",
                                    actionLabel = "Open with…",
                                    onAction = openExternal
                                )
                            }
                            if (doc.hadInvalidUtf8) {
                                DocumentNoticeBanner(
                                    text = "Some characters could not be decoded as UTF-8 and were replaced."
                                )
                            }
                            val vScroll = rememberScrollState()
                            val hScroll = rememberScrollState()
                            val textStyle = MaterialTheme.typography.bodyMedium.copy(
                                fontFamily = if (useMonospace) FontFamily.Monospace else FontFamily.Default,
                                lineHeight = 21.sp
                            )
                            val scrollModifier = if (wrapLines) {
                                Modifier
                                    .fillMaxSize()
                                    .verticalScroll(vScroll)
                                    .padding(16.dp)
                            } else {
                                Modifier
                                    .fillMaxSize()
                                    .verticalScroll(vScroll)
                                    .horizontalScroll(hScroll)
                                    .padding(16.dp)
                            }
                            SelectionContainer {
                                Text(
                                    text = doc.text.ifEmpty { "This file is empty." },
                                    style = textStyle,
                                    softWrap = wrapLines,
                                    color = if (doc.text.isEmpty()) {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    } else {
                                        MaterialTheme.colorScheme.onBackground
                                    },
                                    modifier = scrollModifier
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showMeteredConfirm) {
        AlertDialog(
            onDismissRequest = {
                showMeteredConfirm = false
                onClose()
            },
            title = { Text("Open file on mobile data?") },
            text = {
                Text(
                    "Decrypting ${file.displayName} (${formatPlainBytes(file.plainSizeBytes)}) " +
                        "will download it over your metered/mobile connection."
                )
            },
            confirmButton = {
                Button(onClick = {
                    showMeteredConfirm = false
                    startDecrypt()
                }) { Text("Decrypt & View") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showMeteredConfirm = false
                    onClose()
                }) { Text("Cancel") }
            }
        )
    }

    if (showInfoSheet) {
        FileMetadataInfoSheet(file = file, allFolders = allFolders, onDismiss = { showInfoSheet = false })
    }
    if (showMoveSheet) {
        MoveDestinationSheet(
            target = MoveTarget.Files(listOf(file.fileId), file.folderId),
            allFolders = allFolders,
            onDismiss = { showMoveSheet = false },
            onSelectDestination = { destination ->
                showMoveSheet = false
                onMoveFileToFolder(file.fileId, destination)
            },
            onCreateFolder = onCreateFolder
        )
    }
    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("Delete file?") },
            text = { Text("Remove ${file.displayName} from your vault? Local device copies are not deleted.") },
            confirmButton = {
                Button(onClick = {
                    showDeleteConfirm = false
                    onDeleteFile(file)
                    onClose()
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("Cancel") }
            }
        )
    }
}
