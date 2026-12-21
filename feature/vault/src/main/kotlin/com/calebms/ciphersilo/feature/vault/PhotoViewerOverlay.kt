package com.calebms.ciphersilo.feature.vault

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.MediaPreviewSource
import com.calebms.ciphersilo.core.model.PreviewLoadState
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import kotlin.math.abs

private val ObsidianBackdrop = Color(0xFF050908)
private const val AUTO_PREVIEW_MAX_BYTES = 10L * 1024L * 1024L

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PhotoViewerOverlay(
    photos: List<VaultFile>,
    initialFileId: String,
    allFolders: List<VaultFolder>,
    previewSource: MediaPreviewSource,
    flagSecureEnabled: Boolean,
    restoreLightSystemBars: Boolean,
    onClose: () -> Unit,
    onDownloadFile: (VaultFile) -> Unit,
    onMoveFileToFolder: (fileId: String, targetFolder: VaultFolder) -> Unit,
    onCreateFolder: suspend (parentId: String, name: String) -> com.calebms.ciphersilo.core.model.CipherSiloResult<VaultFolder>,
    onDeleteFile: (VaultFile) -> Unit
) {
    if (photos.isEmpty()) {
        LaunchedEffect(Unit) { onClose() }
        return
    }

    BackHandler(onBack = onClose)
    MediaViewerWindowEffects(
        flagSecureEnabled = flagSecureEnabled,
        restoreLightSystemBars = restoreLightSystemBars
    )

    val initialIndex = remember(photos, initialFileId) {
        photos.indexOfFirst { it.fileId == initialFileId }.coerceAtLeast(0)
    }
    val pagerState = rememberPagerState(initialPage = initialIndex, pageCount = { photos.size })
    val scaleByPage = remember { mutableStateMapOf<Int, Float>() }
    var chromeVisible by remember { mutableStateOf(true) }
    var dismissDragOffsetY by remember { mutableFloatStateOf(0f) }

    var showInfoSheet by remember { mutableStateOf(false) }
    var showMoveSheet by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    val currentFile = photos[pagerState.currentPage.coerceIn(0, photos.lastIndex)]
    val currentScale = scaleByPage[pagerState.currentPage] ?: 1f

    // Retain only previews within [current-1, current+1] and wipe everything on exit.
    LaunchedEffect(pagerState.currentPage, photos) {
        val keep = mutableSetOf<String>()
        for (idx in (pagerState.currentPage - 1)..(pagerState.currentPage + 1)) {
            photos.getOrNull(idx)?.fileId?.let { keep.add(it) }
        }
        previewSource.retainOnlyPreviews(keep)
    }
    DisposableEffect(Unit) {
        onDispose { previewSource.clearAllPreviews() }
    }

    val backdropAlpha = (1f - (abs(dismissDragOffsetY) / 900f)).coerceIn(0.35f, 1f)
    val dateFormatter = remember { DateFormat.getDateInstance(DateFormat.MEDIUM) }
    val dateLabel = remember(currentFile.originalCreatedAtEpochMs, currentFile.updatedAtEpochMs) {
        val ts = if (currentFile.originalCreatedAtEpochMs > 0L) {
            currentFile.originalCreatedAtEpochMs
        } else {
            currentFile.updatedAtEpochMs
        }
        if (ts > 0L) dateFormatter.format(Date(ts)) else ""
    }

    if (showInfoSheet) {
        FileMetadataInfoSheet(
            file = currentFile,
            allFolders = allFolders,
            onDismiss = { showInfoSheet = false }
        )
    }

    if (showMoveSheet) {
        MoveDestinationSheet(
            target = MoveTarget.Files(listOf(currentFile.fileId), currentFile.folderId),
            allFolders = allFolders,
            onDismiss = { showMoveSheet = false },
            onSelectDestination = { destination ->
                showMoveSheet = false
                onMoveFileToFolder(currentFile.fileId, destination)
            },
            onCreateFolder = onCreateFolder
        )
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("Delete photo?") },
            text = {
                Text(
                    "\"${currentFile.displayName}\" (${formatPlainBytes(currentFile.plainSizeBytes)}) " +
                        "will be permanently removed from your vault."
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    onClick = {
                        showDeleteConfirm = false
                        onDeleteFile(currentFile)
                        if (photos.size <= 1) onClose()
                    }
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("Cancel") }
            }
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBackdrop.copy(alpha = backdropAlpha))
    ) {
        HorizontalPager(
            state = pagerState,
            userScrollEnabled = currentScale <= 1.01f,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { translationY = dismissDragOffsetY }
        ) { page ->
            val photo = photos[page]
            PhotoViewerPage(
                file = photo,
                isActivePage = pagerState.currentPage == page,
                previewSource = previewSource,
                onScaleChanged = { newScale -> scaleByPage[page] = newScale },
                onSingleTap = { chromeVisible = !chromeVisible },
                onDismissDrag = { deltaY ->
                    dismissDragOffsetY = (dismissDragOffsetY + deltaY).coerceAtLeast(0f)
                },
                onDismissDragEnd = {
                    if (dismissDragOffsetY > 220f) {
                        onClose()
                    } else {
                        dismissDragOffsetY = 0f
                    }
                }
            )
        }

        // Top overlay chrome
        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent)
                        )
                    )
                    .safeDrawingPadding()
                    .padding(horizontal = 8.dp, vertical = 6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onClose) {
                        Icon(
                            Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                            tint = Color.White
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = currentFile.displayName,
                            style = MaterialTheme.typography.titleSmall,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.MiddleEllipsis
                        )
                        if (dateLabel.isNotEmpty()) {
                            Text(
                                text = dateLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White.copy(alpha = 0.75f)
                            )
                        }
                    }
                    IconButton(onClick = { showInfoSheet = true }) {
                        Icon(
                            Icons.Rounded.Info,
                            contentDescription = "Info",
                            tint = Color.White
                        )
                    }
                }
            }
        }

        // Bottom overlay chrome
        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.76f))
                        )
                    )
                    .safeDrawingPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (currentFile.localPresenceState == LocalPresenceState.LOCAL_AND_BACKED_UP) {
                        ViewerActionButton(
                            icon = Icons.Rounded.CheckCircle,
                            label = "Saved",
                            onClick = {},
                            enabled = false
                        )
                    } else {
                        ViewerActionButton(
                            icon = Icons.Rounded.Download,
                            label = "Download",
                            onClick = { onDownloadFile(currentFile) }
                        )
                    }
                    ViewerActionButton(
                        icon = Icons.AutoMirrored.Rounded.DriveFileMove,
                        label = "Move",
                        onClick = { showMoveSheet = true }
                    )
                    ViewerActionButton(
                        icon = Icons.Rounded.Info,
                        label = "Info",
                        onClick = { showInfoSheet = true }
                    )
                    ViewerActionButton(
                        icon = Icons.Rounded.Delete,
                        label = "Delete",
                        onClick = { showDeleteConfirm = true }
                    )
                }
            }
        }
    }
}

@Composable
private fun ViewerActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true
) {
    val tint = if (enabled) Color.White else Color(0xFF4ADE80)
    Column(
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        IconButton(onClick = onClick, enabled = enabled) {
            Icon(icon, contentDescription = label, tint = tint)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = tint
        )
    }
}

@Composable
private fun PhotoViewerPage(
    file: VaultFile,
    isActivePage: Boolean,
    previewSource: MediaPreviewSource,
    onScaleChanged: (Float) -> Unit,
    onSingleTap: () -> Unit,
    onDismissDrag: (Float) -> Unit,
    onDismissDragEnd: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val imageLoader = remember(context) { VaultImageLoaderHolder.get(context) }

    val hasLocalCopy = file.localPresenceState == LocalPresenceState.LOCAL_AND_BACKED_UP &&
        !file.localUri.isNullOrBlank()
    var localFailed by remember(file.fileId, file.localUri) { mutableStateOf(false) }
    var previewState by remember(file.fileId) { mutableStateOf<PreviewLoadState>(PreviewLoadState.Idle) }
    var previewJob by remember(file.fileId) { mutableStateOf<Job?>(null) }
    var showMeteredConfirm by remember(file.fileId) { mutableStateOf(false) }

    val startCloudPreview: () -> Unit = {
        previewJob?.cancel()
        previewJob = scope.launch {
            previewSource.loadPreview(file).collect { state ->
                previewState = state
            }
        }
    }

    LaunchedEffect(file.fileId, isActivePage) {
        if (isActivePage && !hasLocalCopy && previewState is PreviewLoadState.Idle) {
            val cached = previewSource.getCachedPreviewUri(file.fileId)
            if (cached != null) {
                previewState = PreviewLoadState.Ready(cached)
            } else if (file.plainSizeBytes <= AUTO_PREVIEW_MAX_BYTES && !isMeteredNetwork(context)) {
                startCloudPreview()
            }
        }
    }

    DisposableEffect(file.fileId) {
        onDispose { previewJob?.cancel() }
    }

    if (showMeteredConfirm) {
        AlertDialog(
            onDismissRequest = { showMeteredConfirm = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("Load preview on metered network?") },
            text = {
                Text(
                    "\"${file.displayName}\" is ${formatPlainBytes(file.plainSizeBytes)}. " +
                        "Decrypting a temporary preview will use mobile/metered data."
                )
            },
            confirmButton = {
                Button(onClick = {
                    showMeteredConfirm = false
                    startCloudPreview()
                }) { Text("Load Preview") }
            },
            dismissButton = {
                TextButton(onClick = { showMeteredConfirm = false }) { Text("Cancel") }
            }
        )
    }

    val uriToRender = when {
        hasLocalCopy && !localFailed -> file.localUri
        previewState is PreviewLoadState.Ready -> (previewState as PreviewLoadState.Ready).localFileUri
        else -> null
    }

    if (uriToRender != null) {
        ZoomablePhotoSurface(
            uri = uriToRender,
            contentDescription = file.displayName,
            imageLoader = imageLoader,
            onError = {
                if (hasLocalCopy && !localFailed) {
                    localFailed = true
                } else {
                    previewState = PreviewLoadState.Error("Unable to decode image preview.")
                }
            },
            onScaleChanged = onScaleChanged,
            onSingleTap = onSingleTap,
            onDismissDrag = onDismissDrag,
            onDismissDragEnd = onDismissDragEnd
        )
    } else {
        // Cloud-only or missing-local state
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures(onTap = { onSingleTap() })
                }
                .padding(32.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color(0xFF101916),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = if (localFailed) Icons.Rounded.CloudDownload else Icons.Rounded.Image,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(44.dp)
                    )
                    Text(
                        text = file.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        maxLines = 2,
                        overflow = TextOverflow.MiddleEllipsis,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = if (localFailed) {
                            "Local copy missing • ${formatPlainBytes(file.plainSizeBytes)}"
                        } else {
                            "Cloud only • ${formatPlainBytes(file.plainSizeBytes)}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.72f),
                        textAlign = TextAlign.Center
                    )

                    when (val p = previewState) {
                        is PreviewLoadState.Loading -> {
                            Spacer(Modifier.height(4.dp))
                            if (p.totalBytes > 0L) {
                                LinearProgressIndicator(
                                    progress = { (p.bytesDecrypted.toFloat() / p.totalBytes.toFloat()).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Text(
                                    text = "${formatPlainBytes(p.bytesDecrypted)} / ${formatPlainBytes(p.totalBytes)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.White.copy(alpha = 0.75f)
                                )
                            } else {
                                CircularProgressIndicator(modifier = Modifier.size(28.dp))
                            }
                            OutlinedButton(onClick = {
                                previewJob?.cancel()
                                previewJob = null
                                previewSource.clearPreview(file.fileId)
                                previewState = PreviewLoadState.Idle
                            }) {
                                Text("Cancel", color = Color.White)
                            }
                        }
                        is PreviewLoadState.Error -> {
                            Text(
                                text = p.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                textAlign = TextAlign.Center
                            )
                            Button(onClick = startCloudPreview) {
                                Text("Retry Preview")
                            }
                        }
                        else -> {
                            Button(onClick = {
                                if (file.plainSizeBytes > AUTO_PREVIEW_MAX_BYTES && isMeteredNetwork(context)) {
                                    showMeteredConfirm = true
                                } else {
                                    startCloudPreview()
                                }
                            }) {
                                Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(if (localFailed) "Preview from cloud" else "Load Preview")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ZoomablePhotoSurface(
    uri: String,
    contentDescription: String,
    imageLoader: coil.ImageLoader,
    onError: () -> Unit,
    onScaleChanged: (Float) -> Unit,
    onSingleTap: () -> Unit,
    onDismissDrag: (Float) -> Unit,
    onDismissDragEnd: () -> Unit
) {
    val context = LocalContext.current
    var scale by remember(uri) { mutableFloatStateOf(1f) }
    var offset by remember(uri) { mutableStateOf(Offset.Zero) }

    LaunchedEffect(scale) {
        onScaleChanged(scale)
    }

    val request = remember(uri) {
        ImageRequest.Builder(context)
            .data(uri)
            .crossfade(true)
            .build()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(uri) {
                detectTapGestures(
                    onTap = { onSingleTap() },
                    onDoubleTap = {
                        if (scale > 1.05f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                        }
                    }
                )
            }
            .pointerInput(uri) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var draggingVerticallyToDismiss = false
                    var totalDragY = 0f
                    var totalDragX = 0f
                    do {
                        val event = awaitPointerEvent()
                        val pointerCount = event.changes.count { it.pressed }
                        val zoomChange = event.calculateZoom()
                        val panChange = event.calculatePan()

                        if (pointerCount >= 2 || scale > 1.01f) {
                            val newScale = (scale * zoomChange).coerceIn(1f, 4f)
                            scale = newScale
                            if (newScale > 1.01f) {
                                offset = clampOffset(offset + panChange, newScale, size)
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            } else {
                                offset = Offset.Zero
                            }
                            draggingVerticallyToDismiss = false
                        } else if (pointerCount == 1) {
                            totalDragX += panChange.x
                            totalDragY += panChange.y
                            if (!draggingVerticallyToDismiss && totalDragY > 18f && abs(totalDragY) > abs(totalDragX) * 1.4f) {
                                draggingVerticallyToDismiss = true
                            }
                            if (draggingVerticallyToDismiss) {
                                onDismissDrag(panChange.y)
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        }
                    } while (event.changes.any { it.pressed })

                    if (draggingVerticallyToDismiss) {
                        onDismissDragEnd()
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        AsyncImage(
            model = request,
            imageLoader = imageLoader,
            contentDescription = contentDescription,
            contentScale = ContentScale.Fit,
            onError = { onError() },
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                }
        )
    }
}

private fun clampOffset(raw: Offset, scale: Float, containerSize: IntSize): Offset {
    val maxX = ((containerSize.width * (scale - 1f)) / 2f).coerceAtLeast(0f)
    val maxY = ((containerSize.height * (scale - 1f)) / 2f).coerceAtLeast(0f)
    return Offset(
        x = raw.x.coerceIn(-maxX, maxX),
        y = raw.y.coerceIn(-maxY, maxY)
    )
}
