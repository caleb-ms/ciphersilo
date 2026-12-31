package com.calebms.ciphersilo.feature.vault

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.MediaPreviewSource
import com.calebms.ciphersilo.core.model.PreviewLoadState
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

private data class PdfPageMetrics(val width: Int, val height: Int)

private class PdfRenderHandle(
    val pfd: ParcelFileDescriptor,
    val renderer: PdfRenderer,
    val pageMetrics: List<PdfPageMetrics>,
    val mutex: Mutex = Mutex()
) {
    val pageCount: Int get() = pageMetrics.size

    fun close() {
        runCatching { renderer.close() }
        runCatching { pfd.close() }
    }
}

private sealed interface PdfLoadError {
    data class PasswordProtected(val message: String) : PdfLoadError
    data class CorruptOrUnsupported(val message: String) : PdfLoadError
}

@Composable
fun PdfViewerOverlay(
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
    val density = LocalDensity.current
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

    var renderHandle by remember(file.fileId) { mutableStateOf<PdfRenderHandle?>(null) }
    var pdfError by remember(file.fileId) { mutableStateOf<PdfLoadError?>(null) }
    var isOpeningPdf by remember(file.fileId) { mutableStateOf(false) }
    var handedOffToExternal by remember(file.fileId) { mutableStateOf(false) }
    var reloadTrigger by remember(file.fileId) { mutableIntStateOf(0) }

    var zoomScale by remember(file.fileId) { mutableFloatStateOf(1f) }
    var panX by remember(file.fileId) { mutableFloatStateOf(0f) }
    var panY by remember(file.fileId) { mutableFloatStateOf(0f) }

    var menuOpen by remember { mutableStateOf(false) }
    var showInfoSheet by remember { mutableStateOf(false) }
    var showMoveSheet by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showJumpDialog by remember { mutableStateOf(false) }
    var jumpInput by remember { mutableStateOf("") }
    var jumpError by remember { mutableStateOf<String?>(null) }

    val listState = rememberLazyListState()
    val currentPageOneBased by remember {
        derivedStateOf {
            val total = renderHandle?.pageCount ?: 0
            if (total == 0) 0 else (listState.firstVisibleItemIndex + 1).coerceIn(1, total)
        }
    }

    val bitmapCache = remember(file.fileId) {
        val maxKb = minOf(24 * 1024, (Runtime.getRuntime().maxMemory() / 1024L / 8L).toInt()).coerceAtLeast(4 * 1024)
        object : LruCache<Int, Bitmap>(maxKb) {
            override fun sizeOf(key: Int, value: Bitmap): Int =
                (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    val startDecrypt: () -> Unit = {
        previewJob?.cancel()
        pdfError = null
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
        renderHandle?.close()
        renderHandle = null
        bitmapCache.evictAll()
        pdfError = null
        isOpeningPdf = true

        val result = withContext(Dispatchers.IO) {
            val pfd = openReadOnlyFileDescriptor(context, uri)
                ?: return@withContext Result.failure<PdfRenderHandle>(IOException("Unable to open PDF file."))
            try {
                val renderer = PdfRenderer(pfd)
                val count = renderer.pageCount
                if (count <= 0) {
                    runCatching { renderer.close() }
                    runCatching { pfd.close() }
                    return@withContext Result.failure<PdfRenderHandle>(IOException("This PDF contains no pages."))
                }
                val metrics = List(count) { idx ->
                    renderer.openPage(idx).use { page ->
                        PdfPageMetrics(page.width.coerceAtLeast(1), page.height.coerceAtLeast(1))
                    }
                }
                Result.success(PdfRenderHandle(pfd, renderer, metrics))
            } catch (se: SecurityException) {
                runCatching { pfd.close() }
                Result.failure(se)
            } catch (t: Throwable) {
                runCatching { pfd.close() }
                Result.failure(t)
            }
        }

        isOpeningPdf = false
        result.fold(
            onSuccess = { renderHandle = it },
            onFailure = { err ->
                pdfError = when (err) {
                    is SecurityException -> PdfLoadError.PasswordProtected(
                        "This PDF is password-protected. Open it with an external PDF reader to unlock it."
                    )
                    else -> PdfLoadError.CorruptOrUnsupported(
                        err.message?.takeIf { it.isNotBlank() }
                            ?: "This PDF appears corrupted or uses an unsupported format."
                    )
                }
            }
        )
    }

    DisposableEffect(file.fileId) {
        onDispose {
            previewJob?.cancel()
            renderHandle?.close()
            renderHandle = null
            bitmapCache.evictAll()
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
            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onClose) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back"
                    )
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
                IconButton(onClick = openExternal) {
                    Icon(
                        imageVector = Icons.Rounded.OpenInNew,
                        contentDescription = "Open with…"
                    )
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
                            title = if (err.isInsufficientStorage) "Not enough storage" else "Unable to decrypt PDF",
                            message = err.message,
                            onOpenWith = null,
                            onRetry = { startDecrypt() }
                        )
                    }
                    pdfError != null -> {
                        val err = pdfError!!
                        val title = if (err is PdfLoadError.PasswordProtected) {
                            "Password-protected PDF"
                        } else {
                            "Unable to render PDF"
                        }
                        val msg = when (err) {
                            is PdfLoadError.PasswordProtected -> err.message
                            is PdfLoadError.CorruptOrUnsupported -> err.message
                        }
                        DocumentErrorView(
                            title = title,
                            message = msg,
                            onOpenWith = openExternal,
                            onRetry = if (err is PdfLoadError.CorruptOrUnsupported) {
                                { reloadTrigger++ }
                            } else {
                                null
                            }
                        )
                    }
                    isOpeningPdf || renderHandle == null -> {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(modifier = Modifier.size(36.dp))
                        }
                    }
                    else -> {
                        val handle = renderHandle!!
                        BoxWithConstraints(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                        ) {
                            val containerWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
                            val containerHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
                            val horizontalPaddingPx = with(density) { 24.dp.toPx() }
                            val targetRenderWidthPx = ((containerWidthPx - horizontalPaddingPx).toInt())
                                .coerceIn(320, 2048)

                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .pointerInput(handle) {
                                        detectTapGestures(
                                            onDoubleTap = {
                                                if (zoomScale > 1.05f) {
                                                    zoomScale = 1f
                                                    panX = 0f
                                                    panY = 0f
                                                } else {
                                                    zoomScale = 2.5f
                                                }
                                            }
                                        )
                                    }
                                    .pointerInput(handle) {
                                        awaitEachGesture {
                                            awaitFirstDown(requireUnconsumed = false)
                                            do {
                                                val event = awaitPointerEvent()
                                                val pressedCount = event.changes.count { it.pressed }
                                                if (pressedCount >= 2) {
                                                    val zoomChange = event.calculateZoom()
                                                    val panChange = event.calculatePan()
                                                    val nextScale = (zoomScale * zoomChange).coerceIn(1f, 4f)
                                                    zoomScale = nextScale
                                                    if (nextScale <= 1.01f) {
                                                        panX = 0f
                                                        panY = 0f
                                                    } else {
                                                        val maxPanX = containerWidthPx * (nextScale - 1f) / 2f
                                                        val maxPanY = containerHeightPx * (nextScale - 1f) / 2f
                                                        panX = (panX + panChange.x).coerceIn(-maxPanX, maxPanX)
                                                        panY = (panY + panChange.y).coerceIn(-maxPanY, maxPanY)
                                                    }
                                                    event.changes.forEach { it.consume() }
                                                } else if (zoomScale > 1.01f) {
                                                    val panChange = event.calculatePan()
                                                    val maxPanX = containerWidthPx * (zoomScale - 1f) / 2f
                                                    val maxPanY = containerHeightPx * (zoomScale - 1f) / 2f
                                                    panX = (panX + panChange.x).coerceIn(-maxPanX, maxPanX)
                                                    panY = (panY + panChange.y).coerceIn(-maxPanY, maxPanY)
                                                    if (kotlin.math.abs(panChange.x) > 0.5f) {
                                                        event.changes.forEach { it.consume() }
                                                    }
                                                }
                                            } while (event.changes.any { it.pressed })
                                        }
                                    }
                                    .graphicsLayer {
                                        scaleX = zoomScale
                                        scaleY = zoomScale
                                        translationX = panX
                                        translationY = panY
                                    }
                            ) {
                                LazyColumn(
                                    state = listState,
                                    modifier = Modifier.fillMaxSize(),
                                    contentPadding = PaddingValues(
                                        start = 12.dp,
                                        end = 12.dp,
                                        top = 12.dp,
                                        bottom = 76.dp
                                    ),
                                    verticalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    items(
                                        count = handle.pageCount,
                                        key = { pageIndex -> pageIndex }
                                    ) { pageIndex ->
                                        val metrics = handle.pageMetrics[pageIndex]
                                        val aspect = metrics.width.toFloat() / metrics.height.toFloat()
                                        PdfPageCard(
                                            pageIndex = pageIndex,
                                            aspectRatio = aspect,
                                            targetWidthPx = targetRenderWidthPx,
                                            handle = handle,
                                            cache = bitmapCache
                                        )
                                    }
                                }
                            }

                            // Clickable page counter pill ("2 / 14")
                            Surface(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .navigationBarsPadding()
                                    .padding(bottom = 16.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .clickable {
                                        jumpInput = currentPageOneBased.toString()
                                        jumpError = null
                                        showJumpDialog = true
                                    },
                                shape = RoundedCornerShape(999.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                shadowElevation = 4.dp
                            ) {
                                Text(
                                    text = "$currentPageOneBased / ${handle.pageCount}",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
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
            title = { Text("Open PDF on mobile data?") },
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

    if (showJumpDialog) {
        val total = renderHandle?.pageCount ?: 1
        val confirmJump: () -> Unit = {
            val target = jumpInput.trim().toIntOrNull()
            if (target == null || target !in 1..total) {
                jumpError = "Enter a page between 1 and $total."
            } else {
                showJumpDialog = false
                jumpError = null
                scope.launch {
                    listState.scrollToItem(target - 1)
                }
            }
        }
        AlertDialog(
            onDismissRequest = { showJumpDialog = false },
            title = { Text("Jump to page") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = jumpInput,
                        onValueChange = {
                            jumpInput = it.filter(Char::isDigit)
                            jumpError = null
                        },
                        singleLine = true,
                        label = { Text("Page (1–$total)") },
                        isError = jumpError != null,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Go
                        ),
                        keyboardActions = KeyboardActions(onGo = { confirmJump() })
                    )
                    jumpError?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = confirmJump) { Text("Go") }
            },
            dismissButton = {
                TextButton(onClick = { showJumpDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showInfoSheet) {
        FileMetadataInfoSheet(
            file = file,
            allFolders = allFolders,
            onDismiss = { showInfoSheet = false }
        )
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
private fun PdfPageCard(
    pageIndex: Int,
    aspectRatio: Float,
    targetWidthPx: Int,
    handle: PdfRenderHandle,
    cache: LruCache<Int, Bitmap>
) {
    var bitmap by remember(handle, pageIndex, targetWidthPx) {
        mutableStateOf(cache.get(pageIndex))
    }

    LaunchedEffect(handle, pageIndex, targetWidthPx) {
        cache.get(pageIndex)?.let {
            bitmap = it
            return@LaunchedEffect
        }
        val rendered = withContext(Dispatchers.IO) {
            handle.mutex.withLock {
                cache.get(pageIndex)?.let { return@withLock it }
                runCatching {
                    handle.renderer.openPage(pageIndex).use { page ->
                        val ratio = page.height.toFloat() / page.width.coerceAtLeast(1).toFloat()
                        var renderW = targetWidthPx.coerceIn(320, 2048)
                        var renderH = (renderW * ratio).toInt().coerceAtLeast(1)
                        if (renderH > 2880) {
                            renderH = 2880
                            renderW = (renderH / ratio).toInt().coerceAtLeast(1)
                        }
                        val bmp = Bitmap.createBitmap(renderW, renderH, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(bmp)
                        canvas.drawColor(AndroidColor.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        cache.put(pageIndex, bmp)
                        bmp
                    }
                }.getOrNull()
            }
        }
        bitmap = rendered
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(aspectRatio.coerceIn(0.3f, 3.5f)),
        shape = RoundedCornerShape(8.dp),
        color = Color.White,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 2.dp
    ) {
        val current = bitmap
        if (current != null && !current.isRecycled) {
            Image(
                bitmap = current.asImageBitmap(),
                contentDescription = "Page ${pageIndex + 1}",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            }
        }
    }
}
