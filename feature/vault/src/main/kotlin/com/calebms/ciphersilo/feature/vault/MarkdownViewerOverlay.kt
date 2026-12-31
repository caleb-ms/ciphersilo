package com.calebms.ciphersilo.feature.vault

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.ClickableText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ImageNotSupported
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Visibility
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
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

private const val LINK_ANNOTATION_TAG = "md_url"

@Composable
fun MarkdownViewerOverlay(
    file: VaultFile,
    allFolders: List<VaultFolder>,
    previewSource: MediaPreviewSource,
    flagSecureEnabled: Boolean,
    darkTheme: Boolean,
    restoreLightSystemBars: Boolean,
    onClose: () -> Unit,
    onOpenUrl: (String) -> Unit,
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
    var showRawSource by remember(file.fileId) { mutableStateOf(false) }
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
                ?: return@withContext TextLoadOutcome.Error("Unable to open this Markdown file.")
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

    val parsedBlocks = remember(activeDocument?.text) {
        activeDocument?.text?.let(::parseMarkdownBlocks).orEmpty()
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
                        text = if (showRawSource) "$folderPath • Raw source" else "$folderPath • Markdown",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (activeDocument != null) {
                    IconButton(onClick = { showRawSource = !showRawSource }) {
                        Icon(
                            imageVector = if (showRawSource) Icons.Rounded.Visibility else Icons.Rounded.Code,
                            contentDescription = if (showRawSource) "Show rendered Markdown" else "Show raw source",
                            tint = if (showRawSource) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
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
                            title = "Unable to open Markdown",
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
                            if (showRawSource) {
                                val hScroll = rememberScrollState()
                                SelectionContainer {
                                    Text(
                                        text = doc.text,
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontFamily = FontFamily.Monospace,
                                            lineHeight = 20.sp
                                        ),
                                        color = MaterialTheme.colorScheme.onBackground,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .verticalScroll(vScroll)
                                            .horizontalScroll(hScroll)
                                            .padding(16.dp)
                                    )
                                }
                            } else {
                                SelectionContainer {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .verticalScroll(vScroll)
                                            .padding(horizontal = 16.dp, vertical = 14.dp),
                                        verticalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        if (parsedBlocks.isEmpty()) {
                                            Text(
                                                text = "This file is empty.",
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        } else {
                                            parsedBlocks.forEach { block ->
                                                MarkdownBlockView(block = block, onOpenUrl = onOpenUrl)
                                            }
                                        }
                                        Spacer(Modifier.height(24.dp))
                                    }
                                }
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

@Composable
private fun MarkdownBlockView(
    block: MarkdownBlock,
    onOpenUrl: (String) -> Unit
) {
    when (block) {
        is MarkdownBlock.Heading -> {
            val style = when (block.level) {
                1 -> MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold)
                2 -> MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                3 -> MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                4 -> MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                else -> MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold)
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                MarkdownInlineText(
                    inlines = block.inlines,
                    baseStyle = style.copy(color = MaterialTheme.colorScheme.onBackground),
                    onOpenUrl = onOpenUrl
                )
                if (block.level <= 2) {
                    HorizontalDivider(
                        color = if (block.level == 1) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        }
                    )
                }
            }
        }
        is MarkdownBlock.Paragraph -> {
            val imageOnly = block.inlines.filterIsInstance<MarkdownInline.ImagePlaceholder>()
            if (imageOnly.size == block.inlines.size && imageOnly.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    imageOnly.forEach { img ->
                        MarkdownImagePlaceholderChip(img)
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    MarkdownInlineText(
                        inlines = block.inlines,
                        baseStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onBackground,
                            lineHeight = 22.sp
                        ),
                        onOpenUrl = onOpenUrl
                    )
                    imageOnly.forEach { img ->
                        MarkdownImagePlaceholderChip(img)
                    }
                }
            }
        }
        is MarkdownBlock.CodeBlock -> {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column {
                    if (!block.language.isNullOrBlank()) {
                        Text(
                            text = block.language,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                                .padding(horizontal = 12.dp, vertical = 4.dp)
                        )
                    }
                    Text(
                        text = block.code,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 19.sp
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(12.dp)
                    )
                }
            }
        }
        is MarkdownBlock.BlockQuote -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .background(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = RoundedCornerShape(topEnd = 8.dp, bottomEnd = 8.dp)
                    )
            ) {
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .fillMaxHeight()
                        .background(MaterialTheme.colorScheme.primary)
                )
                Box(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    MarkdownInlineText(
                        inlines = block.inlines,
                        baseStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontStyle = FontStyle.Italic,
                            lineHeight = 21.sp
                        ),
                        onOpenUrl = onOpenUrl
                    )
                }
            }
        }
        is MarkdownBlock.BulletList -> {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                block.items.forEach { item ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (item.checked != null) {
                            Icon(
                                imageVector = if (item.checked) {
                                    Icons.Rounded.CheckBox
                                } else {
                                    Icons.Rounded.CheckBoxOutlineBlank
                                },
                                contentDescription = if (item.checked) "Checked" else "Unchecked",
                                tint = if (item.checked) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.padding(top = 2.dp).size(18.dp)
                            )
                        } else {
                            Text(
                                text = "•",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(start = 6.dp, end = 2.dp)
                            )
                        }
                        MarkdownInlineText(
                            inlines = item.inlines,
                            baseStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onBackground,
                                lineHeight = 21.sp
                            ),
                            onOpenUrl = onOpenUrl,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
        is MarkdownBlock.OrderedList -> {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                block.items.forEachIndexed { index, item ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "${index + 1}.",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 2.dp)
                        )
                        MarkdownInlineText(
                            inlines = item.inlines,
                            baseStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onBackground,
                                lineHeight = 21.sp
                            ),
                            onOpenUrl = onOpenUrl,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
        is MarkdownBlock.Table -> {
            val hScroll = rememberScrollState()
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                color = MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Column(modifier = Modifier.horizontalScroll(hScroll)) {
                    Row(
                        modifier = Modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    ) {
                        block.headers.forEach { headerInlines ->
                            Box(
                                modifier = Modifier
                                    .widthIn(min = 96.dp, max = 220.dp)
                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                            ) {
                                MarkdownInlineText(
                                    inlines = headerInlines,
                                    baseStyle = MaterialTheme.typography.labelLarge.copy(
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    ),
                                    onOpenUrl = onOpenUrl
                                )
                            }
                        }
                    }
                    block.rows.forEachIndexed { rowIdx, row ->
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            modifier = Modifier.background(
                                if (rowIdx % 2 == 1) {
                                    MaterialTheme.colorScheme.surfaceContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerLow
                                }
                            )
                        ) {
                            row.forEach { cellInlines ->
                                Box(
                                    modifier = Modifier
                                        .widthIn(min = 96.dp, max = 220.dp)
                                        .padding(horizontal = 10.dp, vertical = 8.dp)
                                ) {
                                    MarkdownInlineText(
                                        inlines = cellInlines,
                                        baseStyle = MaterialTheme.typography.bodySmall.copy(
                                            color = MaterialTheme.colorScheme.onSurface
                                        ),
                                        onOpenUrl = onOpenUrl
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        MarkdownBlock.HorizontalRule -> {
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 4.dp),
                color = MaterialTheme.colorScheme.outlineVariant
            )
        }
    }
}

@Composable
private fun MarkdownImagePlaceholderChip(image: MarkdownInline.ImagePlaceholder) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.ImageNotSupported,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = if (image.alt.isNotBlank()) "Image blocked: ${image.alt}" else "Image blocked (external)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun MarkdownInlineText(
    inlines: List<MarkdownInline>,
    baseStyle: TextStyle,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val linkColor = MaterialTheme.colorScheme.primary
    val codeBg = MaterialTheme.colorScheme.surfaceContainerHighest
    val codeFg = MaterialTheme.colorScheme.onSurface

    val annotated = remember(inlines, linkColor, codeBg, codeFg) {
        buildAnnotatedString {
            appendInlines(
                inlines = inlines,
                linkColor = linkColor,
                codeBg = codeBg,
                codeFg = codeFg
            )
        }
    }
    val hasLinks = remember(annotated) {
        annotated.getStringAnnotations(LINK_ANNOTATION_TAG, 0, annotated.length).isNotEmpty()
    }

    if (hasLinks) {
        ClickableText(
            text = annotated,
            style = baseStyle,
            modifier = modifier,
            onClick = { offset ->
                annotated.getStringAnnotations(LINK_ANNOTATION_TAG, offset, offset)
                    .firstOrNull()
                    ?.let { annotation ->
                        if (isSafeExternalLinkUrl(annotation.item)) {
                            onOpenUrl(annotation.item)
                        }
                    }
            }
        )
    } else {
        Text(
            text = annotated,
            style = baseStyle,
            modifier = modifier
        )
    }
}

private fun AnnotatedString.Builder.appendInlines(
    inlines: List<MarkdownInline>,
    linkColor: androidx.compose.ui.graphics.Color,
    codeBg: androidx.compose.ui.graphics.Color,
    codeFg: androidx.compose.ui.graphics.Color
) {
    for (inline in inlines) {
        when (inline) {
            is MarkdownInline.Text -> append(inline.value)
            is MarkdownInline.Bold -> {
                pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                appendInlines(inline.children, linkColor, codeBg, codeFg)
                pop()
            }
            is MarkdownInline.Italic -> {
                pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                appendInlines(inline.children, linkColor, codeBg, codeFg)
                pop()
            }
            is MarkdownInline.Strike -> {
                pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough))
                appendInlines(inline.children, linkColor, codeBg, codeFg)
                pop()
            }
            is MarkdownInline.InlineCode -> {
                pushStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = codeBg,
                        color = codeFg
                    )
                )
                append(" ${inline.code} ")
                pop()
            }
            is MarkdownInline.Link -> {
                if (isSafeExternalLinkUrl(inline.url)) {
                    pushStringAnnotation(tag = LINK_ANNOTATION_TAG, annotation = inline.url)
                    pushStyle(
                        SpanStyle(
                            color = linkColor,
                            textDecoration = TextDecoration.Underline
                        )
                    )
                    append(inline.label)
                    pop()
                    pop()
                } else {
                    append(inline.label)
                }
            }
            is MarkdownInline.ImagePlaceholder -> {
                // Rendered separately as a placeholder chip; never auto-fetched.
                val altText = inline.alt.ifBlank { "image" }
                pushStyle(SpanStyle(fontStyle = FontStyle.Italic, color = codeFg.copy(alpha = 0.7f)))
                append("[Image: $altText]")
                pop()
            }
        }
    }
}
