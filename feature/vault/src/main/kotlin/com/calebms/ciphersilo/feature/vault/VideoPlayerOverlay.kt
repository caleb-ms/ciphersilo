package com.calebms.ciphersilo.feature.vault

import android.net.Uri
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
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
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.EncryptedVideoStreamSession
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.MediaPreviewSource
import com.calebms.ciphersilo.core.model.PreviewLoadState
import com.calebms.ciphersilo.core.model.RangeNotSupportedException
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private val VideoBackdrop = Color(0xFF050908)

private sealed interface PlaybackMode {
    data object Idle : PlaybackMode
    data class LocalOrCachedUri(val uri: String) : PlaybackMode
    data class EncryptedStream(val session: EncryptedVideoStreamSession) : PlaybackMode
}

@OptIn(UnstableApi::class)
@Composable
fun VideoPlayerOverlay(
    file: VaultFile,
    allFolders: List<VaultFolder>,
    previewSource: MediaPreviewSource,
    flagSecureEnabled: Boolean,
    restoreLightSystemBars: Boolean,
    onClose: () -> Unit,
    onDownloadFile: (VaultFile) -> Unit,
    onMoveFileToFolder: (fileId: String, targetFolder: VaultFolder) -> Unit,
    onCreateFolder: suspend (parentId: String, name: String) -> CipherSiloResult<VaultFolder>
) {
    BackHandler(onBack = onClose)
    MediaViewerWindowEffects(
        flagSecureEnabled = flagSecureEnabled,
        restoreLightSystemBars = restoreLightSystemBars
    )

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hasLocalCopy = file.localPresenceState == LocalPresenceState.LOCAL_AND_BACKED_UP &&
        !file.localUri.isNullOrBlank()

    var playbackMode by remember(file.fileId, file.localUri) {
        mutableStateOf<PlaybackMode>(
            when {
                hasLocalCopy -> PlaybackMode.LocalOrCachedUri(file.localUri!!)
                else -> PlaybackMode.Idle
            }
        )
    }
    var activeStreamSession by remember(file.fileId) { mutableStateOf<EncryptedVideoStreamSession?>(null) }
    var isBuffering by remember(file.fileId) { mutableStateOf(false) }
    var previewState by remember(file.fileId) { mutableStateOf<PreviewLoadState>(PreviewLoadState.Idle) }
    var previewJob by remember(file.fileId) { mutableStateOf<Job?>(null) }
    var showMeteredConfirm by remember(file.fileId) { mutableStateOf(false) }
    var playbackError by remember(file.fileId) { mutableStateOf<String?>(null) }
    var rangeRejected by remember(file.fileId) { mutableStateOf(false) }

    var showInfoSheet by remember { mutableStateOf(false) }
    var showMoveSheet by remember { mutableStateOf(false) }

    val startCacheFallbackAndPlay: () -> Unit = {
        activeStreamSession?.close()
        activeStreamSession = null
        playbackError = null
        rangeRejected = false
        playbackMode = PlaybackMode.Idle
        previewJob?.cancel()
        previewJob = scope.launch {
            previewSource.loadPreview(file).collect { state ->
                previewState = state
                if (state is PreviewLoadState.Ready) {
                    playbackMode = PlaybackMode.LocalOrCachedUri(state.localFileUri)
                }
            }
        }
    }

    val startEncryptedStream: () -> Unit = {
        playbackError = null
        rangeRejected = false
        activeStreamSession?.close()
        when (val opened = previewSource.openVideoStream(file)) {
            is CipherSiloResult.Success -> {
                activeStreamSession = opened.value
                playbackMode = PlaybackMode.EncryptedStream(opened.value)
            }
            is CipherSiloResult.Failure -> {
                rangeRejected = true
                playbackError = "Streaming unavailable (${opened.error.message}). Download to temporary cache to play."
            }
        }
    }

    // Auto-start zero-disk encrypted streaming on Wi-Fi; confirm on metered/cellular networks.
    LaunchedEffect(file.fileId, hasLocalCopy) {
        if (!hasLocalCopy && playbackMode is PlaybackMode.Idle) {
            if (isMeteredNetwork(context)) {
                showMeteredConfirm = true
            } else {
                startEncryptedStream()
            }
        }
    }

    DisposableEffect(file.fileId) {
        onDispose {
            previewJob?.cancel()
            activeStreamSession?.close()
            activeStreamSession = null
            previewSource.clearPreview(file.fileId)
        }
    }

    if (showMeteredConfirm) {
        AlertDialog(
            onDismissRequest = { showMeteredConfirm = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("Stream video on mobile data?") },
            text = {
                Text(
                    "\"${file.displayName}\" is ${formatPlainBytes(file.plainSizeBytes)}. " +
                        "Streams ~4 MiB encrypted chunks as you watch without saving plaintext to disk."
                )
            },
            confirmButton = {
                Button(onClick = {
                    showMeteredConfirm = false
                    startEncryptedStream()
                }) { Text("Stream Video") }
            },
            dismissButton = {
                TextButton(onClick = { showMeteredConfirm = false }) { Text("Cancel") }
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(VideoBackdrop)
    ) {
        val currentMode = playbackMode
        if (currentMode !is PlaybackMode.Idle && playbackError == null) {
            ExoPlayerSurface(
                mode = currentMode,
                onBufferingChanged = { isBuffering = it },
                onPlaybackError = { err ->
                    val isRangeErr = hasCause<RangeNotSupportedException>(err)
                    rangeRejected = isRangeErr
                    playbackError = if (isRangeErr) {
                        "Your storage server rejected byte-range streaming. You can download to temporary cache or save the file."
                    } else {
                        "Unable to play this video stream directly. Try downloading to temporary cache or saving to your device."
                    }
                    activeStreamSession?.close()
                    activeStreamSession = null
                },
                modifier = Modifier.fillMaxSize()
            )

            if (isBuffering) {
                Surface(
                    modifier = Modifier.align(Alignment.Center),
                    shape = RoundedCornerShape(16.dp),
                    color = Color.Black.copy(alpha = 0.65f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.5.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = if (currentMode is PlaybackMode.EncryptedStream) {
                                "Buffering encrypted stream…"
                            } else {
                                "Buffering…"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White
                        )
                    }
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(28.dp),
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
                            imageVector = if (playbackError != null) Icons.Rounded.ErrorOutline else Icons.Rounded.PlayCircle,
                            contentDescription = null,
                            tint = if (playbackError != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(48.dp)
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
                            text = playbackError
                                ?: "Cloud only • ${formatPlainBytes(file.plainSizeBytes)}\nStreams ~4 MiB chunks as you watch",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (playbackError != null) {
                                MaterialTheme.colorScheme.error
                            } else {
                                Color.White.copy(alpha = 0.72f)
                            },
                            textAlign = TextAlign.Center
                        )

                        if (playbackError != null) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(onClick = startCacheFallbackAndPlay) {
                                    Text("Download to Cache & Play")
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    if (!rangeRejected && !hasLocalCopy) {
                                        OutlinedButton(onClick = startEncryptedStream) {
                                            Text("Retry Stream", color = Color.White)
                                        }
                                    }
                                    OutlinedButton(onClick = { onDownloadFile(file) }) {
                                        Text("Save to Device", color = Color.White)
                                    }
                                }
                            }
                        } else when (val p = previewState) {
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
                                Button(onClick = startCacheFallbackAndPlay) {
                                    Text("Retry Download & Play")
                                }
                            }
                            else -> {
                                Button(onClick = { startEncryptedStream() }) {
                                    Icon(Icons.Rounded.PlayCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Stream Video")
                                }
                                TextButton(onClick = startCacheFallbackAndPlay) {
                                    Text("Download to Cache & Play", color = Color.White.copy(alpha = 0.85f))
                                }
                            }
                        }
                    }
                }
            }
        }

        // Top overlay bar respecting status bar / cutouts
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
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
                Text(
                    text = file.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = { showMoveSheet = true }) {
                    Icon(
                        Icons.AutoMirrored.Rounded.DriveFileMove,
                        contentDescription = "Move",
                        tint = Color.White
                    )
                }
                IconButton(onClick = { showInfoSheet = true }) {
                    Icon(
                        Icons.Rounded.Info,
                        contentDescription = "Info",
                        tint = Color.White
                    )
                }
                if (!hasLocalCopy) {
                    IconButton(onClick = { onDownloadFile(file) }) {
                        Icon(
                            Icons.Rounded.Download,
                            contentDescription = "Save to device",
                            tint = Color.White
                        )
                    }
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun ExoPlayerSurface(
    mode: PlaybackMode,
    onBufferingChanged: (Boolean) -> Unit,
    onPlaybackError: (PlaybackException) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val exoPlayer = remember(context) {
        ExoPlayer.Builder(context).build()
    }

    LaunchedEffect(exoPlayer, mode) {
        when (mode) {
            is PlaybackMode.LocalOrCachedUri -> {
                exoPlayer.setMediaItem(MediaItem.fromUri(Uri.parse(mode.uri)))
                exoPlayer.prepare()
                exoPlayer.playWhenReady = true
            }
            is PlaybackMode.EncryptedStream -> {
                val streamUri = Uri.parse("ciphersilo://stream/${mode.session.fileId}")
                val source = ProgressiveMediaSource.Factory(EncryptedChunkDataSource.Factory(mode.session))
                    .createMediaSource(MediaItem.fromUri(streamUri))
                exoPlayer.setMediaSource(source)
                exoPlayer.prepare()
                exoPlayer.playWhenReady = true
            }
            PlaybackMode.Idle -> Unit
        }
    }

    DisposableEffect(exoPlayer, lifecycleOwner) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                onBufferingChanged(playbackState == Player.STATE_BUFFERING)
            }

            override fun onPlayerError(error: PlaybackException) {
                onBufferingChanged(false)
                onPlaybackError(error)
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                exoPlayer.pause()
            }
        }
        exoPlayer.addListener(listener)
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            PlayerView(ctx).apply {
                useController = true
                player = exoPlayer
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
        },
        update = { view ->
            if (view.player !== exoPlayer) {
                view.player = exoPlayer
            }
        }
    )
}

private inline fun <reified T : Throwable> hasCause(throwable: Throwable?): Boolean {
    var cursor = throwable
    var depth = 0
    while (cursor != null && depth < 10) {
        if (cursor is T) return true
        cursor = cursor.cause
        depth++
    }
    return false
}
