package com.calebms.ciphersilo.feature.vault

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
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
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.EncryptedVideoStreamSession
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.MediaPreviewSource
import com.calebms.ciphersilo.core.model.PreviewLoadState
import com.calebms.ciphersilo.core.model.RangeNotSupportedException
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

private val PLAYBACK_SPEEDS = listOf(1.0f, 1.25f, 1.5f, 2.0f)

private sealed interface AudioPlaybackSource {
    data object Idle : AudioPlaybackSource
    data class LocalOrCachedUri(val uri: String) : AudioPlaybackSource
    data class EncryptedStream(val session: EncryptedVideoStreamSession) : AudioPlaybackSource
}

@OptIn(UnstableApi::class)
@Composable
fun AudioPlayerOverlay(
    file: VaultFile,
    allFolders: List<VaultFolder>,
    previewSource: MediaPreviewSource,
    flagSecureEnabled: Boolean,
    restoreLightSystemBars: Boolean,
    onClose: () -> Unit,
    onDownloadFile: (VaultFile) -> Unit,
    onMoveFileToFolder: (fileId: String, targetFolder: VaultFolder) -> Unit,
    onCreateFolder: suspend (parentId: String, name: String) -> CipherSiloResult<VaultFolder>,
    onDeleteFile: (VaultFile) -> Unit
) {
    BackHandler(onBack = onClose)
    MediaViewerWindowEffects(
        flagSecureEnabled = flagSecureEnabled,
        restoreLightSystemBars = restoreLightSystemBars
    )

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val hasLocalCopy = file.localPresenceState == LocalPresenceState.LOCAL_AND_BACKED_UP &&
        !file.localUri.isNullOrBlank()
    val folderPath = remember(allFolders, file.folderId) {
        resolveFolderPath(allFolders, file.folderId).replace(" / ", " › ")
    }

    var playbackSource by remember(file.fileId, file.localUri) {
        mutableStateOf<AudioPlaybackSource>(
            if (hasLocalCopy) AudioPlaybackSource.LocalOrCachedUri(file.localUri!!) else AudioPlaybackSource.Idle
        )
    }
    var activeStreamSession by remember(file.fileId) { mutableStateOf<EncryptedVideoStreamSession?>(null) }
    var previewState by remember(file.fileId) { mutableStateOf<PreviewLoadState>(PreviewLoadState.Idle) }
    var previewJob by remember(file.fileId) { mutableStateOf<Job?>(null) }
    var showMeteredConfirm by remember(file.fileId) { mutableStateOf(false) }
    var playbackError by remember(file.fileId) { mutableStateOf<String?>(null) }
    var rangeRejected by remember(file.fileId) { mutableStateOf(false) }

    var isBuffering by remember(file.fileId) { mutableStateOf(false) }
    var isPlaying by remember(file.fileId) { mutableStateOf(false) }
    var positionMs by remember(file.fileId) { mutableLongStateOf(0L) }
    var durationMs by remember(file.fileId) { mutableLongStateOf(0L) }
    var isSeeking by remember(file.fileId) { mutableStateOf(false) }
    var seekFraction by remember(file.fileId) { mutableFloatStateOf(0f) }
    var speedIndex by remember(file.fileId) { mutableStateOf(0) }

    var showInfoSheet by remember { mutableStateOf(false) }
    var showMoveSheet by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    val exoPlayer = remember(file.fileId) {
        ExoPlayer.Builder(context).build().apply {
            playWhenReady = true
        }
    }

    val startCacheFallbackAndPlay: () -> Unit = {
        activeStreamSession?.close()
        activeStreamSession = null
        playbackError = null
        rangeRejected = false
        playbackSource = AudioPlaybackSource.Idle
        previewJob?.cancel()
        previewJob = scope.launch {
            previewSource.loadPreview(file).collect { state ->
                previewState = state
                if (state is PreviewLoadState.Ready) {
                    playbackSource = AudioPlaybackSource.LocalOrCachedUri(state.localFileUri)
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
                playbackSource = AudioPlaybackSource.EncryptedStream(opened.value)
            }
            is CipherSiloResult.Failure -> {
                rangeRejected = true
                playbackError = "Streaming unavailable (${opened.error.message}). Download to cache to play."
            }
        }
    }

    LaunchedEffect(file.fileId, hasLocalCopy) {
        if (!hasLocalCopy && playbackSource is AudioPlaybackSource.Idle) {
            if (isMeteredNetwork(context) && file.plainSizeBytes > 5L * 1024L * 1024L) {
                showMeteredConfirm = true
            } else {
                startEncryptedStream()
            }
        }
    }

    LaunchedEffect(playbackSource) {
        when (val src = playbackSource) {
            AudioPlaybackSource.Idle -> Unit
            is AudioPlaybackSource.LocalOrCachedUri -> {
                playbackError = null
                exoPlayer.setMediaItem(MediaItem.fromUri(Uri.parse(src.uri)))
                exoPlayer.prepare()
                exoPlayer.playWhenReady = true
            }
            is AudioPlaybackSource.EncryptedStream -> {
                playbackError = null
                val streamUri = Uri.parse("ciphersilo://stream/${src.session.fileId}")
                val factory = EncryptedChunkDataSource.Factory(src.session)
                val mediaSource = ProgressiveMediaSource.Factory(factory)
                    .createMediaSource(MediaItem.fromUri(streamUri))
                exoPlayer.setMediaSource(mediaSource)
                exoPlayer.prepare()
                exoPlayer.playWhenReady = true
            }
        }
    }

    LaunchedEffect(speedIndex) {
        exoPlayer.setPlaybackSpeed(PLAYBACK_SPEEDS[speedIndex])
    }

    DisposableEffect(exoPlayer, lifecycleOwner) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlaybackStateChanged(state: Int) {
                isBuffering = state == Player.STATE_BUFFERING
                if (exoPlayer.duration > 0L) durationMs = exoPlayer.duration
                if (state == Player.STATE_ENDED) {
                    isPlaying = false
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val isRangeMissing = generateSequence<Throwable>(error) { it.cause }
                    .any { it is RangeNotSupportedException }
                if (isRangeMissing) {
                    rangeRejected = true
                    playbackError = "This bucket does not support HTTP Range streaming. Download to cache to play."
                } else {
                    playbackError = error.localizedMessage ?: "Audio playback failed."
                }
            }
        }
        exoPlayer.addListener(listener)

        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                exoPlayer.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            exoPlayer.removeListener(listener)
            exoPlayer.release()
            previewJob?.cancel()
            activeStreamSession?.close()
            activeStreamSession = null
            previewSource.clearPreview(file.fileId)
        }
    }

    LaunchedEffect(exoPlayer, isSeeking) {
        while (true) {
            if (!isSeeking) {
                positionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                if (exoPlayer.duration > 0L) durationMs = exoPlayer.duration
            }
            delay(250L)
        }
    }

    if (showMeteredConfirm) {
        AlertDialog(
            onDismissRequest = { showMeteredConfirm = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("Stream audio on mobile data?") },
            text = {
                Text(
                    "\"${file.displayName}\" is ${formatPlainBytes(file.plainSizeBytes)}. " +
                        "Streams ~4 MiB encrypted chunks without saving plaintext to disk."
                )
            },
            confirmButton = {
                Button(onClick = {
                    showMeteredConfirm = false
                    startEncryptedStream()
                }) { Text("Stream Audio") }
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

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("Delete \"${file.displayName}\"?") },
            text = { Text("This permanently removes the encrypted audio file from your vault.") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    onClick = {
                        showDeleteConfirm = false
                        onDeleteFile(file)
                        onClose()
                    }
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("Cancel") }
            }
        )
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                IconButton(onClick = onClose) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Close audio player")
                }
                Text(
                    text = "Encrypted Audio",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = { showInfoSheet = true }) {
                    Icon(Icons.Rounded.Info, contentDescription = "File details")
                }
            }

            // Center card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Surface(
                    modifier = Modifier.size(152.dp),
                    shape = RoundedCornerShape(32.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.AudioFile,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(68.dp)
                        )
                    }
                }

                Spacer(Modifier.height(22.dp))

                Text(
                    text = file.displayName,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp)
                )

                Spacer(Modifier.height(8.dp))

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {
                    Text(
                        text = "$folderPath • ${formatPlainBytes(file.plainSizeBytes)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                    )
                }

                Spacer(Modifier.height(20.dp))

                when (val ps = previewState) {
                    is PreviewLoadState.Loading -> {
                        val frac = if (ps.totalBytes > 0L) (ps.bytesDecrypted.toFloat() / ps.totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                            Text(
                                "Decrypting preview (${(frac * 100).toInt()}%)…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    is PreviewLoadState.Error -> {
                        ErrorFallbackRow(ps.message, onRetry = startCacheFallbackAndPlay)
                    }
                    else -> Unit
                }

                playbackError?.let { errMsg ->
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.errorContainer
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    Icons.Rounded.ErrorOutline,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = errMsg,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                            if (rangeRejected) {
                                OutlinedButton(onClick = startCacheFallbackAndPlay) {
                                    Text("Download to Cache & Play")
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                // Seekable progress slider
                val currentSliderValue = when {
                    isSeeking -> seekFraction
                    durationMs > 0L -> (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                    else -> 0f
                }
                Slider(
                    value = currentSliderValue,
                    enabled = durationMs > 0L,
                    onValueChange = { frac ->
                        isSeeking = true
                        seekFraction = frac
                    },
                    onValueChangeFinished = {
                        if (durationMs > 0L) {
                            val targetMs = (seekFraction * durationMs).toLong()
                            exoPlayer.seekTo(targetMs)
                            positionMs = targetMs
                        }
                        isSeeking = false
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = formatAudioDuration(if (isSeeking && durationMs > 0L) (seekFraction * durationMs).toLong() else positionMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = formatAudioDuration(durationMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(Modifier.height(18.dp))

                // Transport controls
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(20.dp)
                ) {
                    IconButton(
                        onClick = {
                            val target = (exoPlayer.currentPosition - 10_000L).coerceAtLeast(0L)
                            exoPlayer.seekTo(target)
                            positionMs = target
                        },
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(Icons.Rounded.Replay10, contentDescription = "Back 10 seconds", modifier = Modifier.size(30.dp))
                    }

                    FilledIconButton(
                        onClick = {
                            if (playbackSource is AudioPlaybackSource.Idle) {
                                startEncryptedStream()
                            } else if (exoPlayer.isPlaying) {
                                exoPlayer.pause()
                            } else {
                                if (exoPlayer.playbackState == Player.STATE_ENDED) {
                                    exoPlayer.seekTo(0L)
                                }
                                exoPlayer.play()
                            }
                        },
                        modifier = Modifier.size(68.dp).clip(CircleShape),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        )
                    ) {
                        if (isBuffering) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(28.dp),
                                strokeWidth = 2.5.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        } else {
                            Icon(
                                imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = if (isPlaying) "Pause" else "Play",
                                modifier = Modifier.size(36.dp)
                            )
                        }
                    }

                    IconButton(
                        onClick = {
                            val maxPos = if (durationMs > 0L) durationMs else Long.MAX_VALUE
                            val target = (exoPlayer.currentPosition + 10_000L).coerceAtMost(maxPos)
                            exoPlayer.seekTo(target)
                            positionMs = target
                        },
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(Icons.Rounded.Forward10, contentDescription = "Forward 10 seconds", modifier = Modifier.size(30.dp))
                    }
                }

                Spacer(Modifier.height(14.dp))

                val speedLabel = PLAYBACK_SPEEDS[speedIndex].let { s ->
                    if (s == s.toInt().toFloat()) "${s.toInt()}x" else "${s}x"
                }
                FilledTonalButton(
                    onClick = { speedIndex = (speedIndex + 1) % PLAYBACK_SPEEDS.size },
                    shape = RoundedCornerShape(999.dp)
                ) {
                    Text("Speed: $speedLabel")
                }
            }

            // Bottom quick actions
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp, horizontal = 12.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    TextButton(onClick = { onDownloadFile(file) }) {
                        Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Download")
                    }
                    TextButton(onClick = { showMoveSheet = true }) {
                        Icon(Icons.AutoMirrored.Rounded.DriveFileMove, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Move")
                    }
                    TextButton(onClick = { showDeleteConfirm = true }) {
                        Icon(
                            Icons.Rounded.Delete,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Delete", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

@Composable
private fun ErrorFallbackRow(message: String, onRetry: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        OutlinedButton(onClick = onRetry) { Text("Retry") }
    }
}

internal fun formatAudioDuration(ms: Long): String {
    if (ms <= 0L) return "0:00"
    val totalSec = ms / 1000L
    val hours = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
    } else {
        String.format(Locale.US, "%d:%02d", mins, secs)
    }
}
