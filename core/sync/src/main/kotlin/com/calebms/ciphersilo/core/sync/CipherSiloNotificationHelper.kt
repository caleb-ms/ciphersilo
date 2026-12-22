package com.calebms.ciphersilo.core.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.ForegroundInfo
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import java.util.Locale

/**
 * Pure, JVM-testable notification policy helpers (no Android framework calls required).
 */
object NotificationPolicy {
    fun shouldPostBackupCompletionAlert(uploadedCount: Int, failedCount: Int): Boolean =
        uploadedCount > 0 && failedCount == 0

    fun computePercent(bytesTransferred: Long, totalBytes: Long): Int {
        if (totalBytes <= 0L) return 0
        return ((bytesTransferred.coerceIn(0L, totalBytes) * 100L) / totalBytes).toInt().coerceIn(0, 100)
    }

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f GiB", safe / (1024.0 * 1024.0 * 1024.0))
            safe >= 1024L * 1024L -> String.format(Locale.US, "%.1f MiB", safe / (1024.0 * 1024.0))
            safe >= 1024L -> String.format(Locale.US, "%.0f KiB", safe / 1024.0)
            else -> "$safe B"
        }
    }

    fun publicProgressTitle(): String = "CipherSilo"
    fun publicUploadProgressText(): String = "Encrypted backup in progress"
    fun publicDownloadProgressText(): String = "Encrypted download in progress"
    fun publicBackupCompleteText(): String = "Backup complete"
    fun publicBackupErrorText(): String = "Backup finished with errors"
    fun publicDownloadCompleteText(): String = "Download complete"
    fun publicDownloadErrorText(): String = "Download failed"
}

/**
 * Throttles notification updates so large transfers stay responsive without hammering NotificationManager.
 */
class NotificationProgressThrottle(
    private val minIntervalMs: Long = 800L,
    private val minPercentDelta: Int = 2,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private var lastItemKey: String? = null
    private var lastPercent: Int = -1
    private var lastEmitMs: Long = 0L

    fun shouldEmit(itemKey: String, percent: Int, force: Boolean = false): Boolean {
        val now = clockMs()
        val clamped = percent.coerceIn(0, 100)
        val itemChanged = lastItemKey != itemKey
        val elapsedEnough = (now - lastEmitMs) >= minIntervalMs
        val deltaEnough = lastPercent < 0 || kotlin.math.abs(clamped - lastPercent) >= minPercentDelta
        val isTerminal = clamped == 100 && lastPercent != 100
        if (force || itemChanged || isTerminal || (elapsedEnough && deltaEnough)) {
            lastItemKey = itemKey
            lastPercent = clamped
            lastEmitMs = now
            return true
        }
        return false
    }

    fun reset() {
        lastItemKey = null
        lastPercent = -1
        lastEmitMs = 0L
    }
}

/**
 * Centralized notification channels, privacy-safe builders, permission guards, and action intents
 * for CipherSilo backup and download transfers.
 *
 * Security invariant: every notification uses [NotificationCompat.VISIBILITY_PRIVATE] with a
 * generic [NotificationCompat.Builder.setPublicVersion] so decrypted filenames NEVER appear on
 * the lock screen.
 */
object CipherSiloNotificationHelper {
    const val LEGACY_SYNC_CHANNEL_ID = "ciphersilo_sync"
    const val LEGACY_ACTIVE_CHANNEL_ID = "ciphersilo_active_transfers"
    const val CHANNEL_ACTIVE_TRANSFERS = "ciphersilo_active_transfers_v2"
    const val CHANNEL_TRANSFER_ALERTS = "ciphersilo_transfer_alerts"

    const val UPLOAD_PROGRESS_ID = 41001
    const val DOWNLOAD_PROGRESS_ID = 41002
    const val UPLOAD_ALERT_ID = 41011
    const val DOWNLOAD_ALERT_ID = 41012

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        // Remove obsolete legacy channels so users only see two clean categories in Settings.
        runCatching { manager.deleteNotificationChannel(LEGACY_SYNC_CHANNEL_ID) }
        runCatching { manager.deleteNotificationChannel(LEGACY_ACTIVE_CHANNEL_ID) }

        // IMPORTANCE_DEFAULT ensures OxygenOS / Android 16 shows ongoing transfers in the main
        // shade and status bar instead of burying them silently; setSound(null, null) + no
        // vibration + setOnlyAlertOnce(true) keeps progress updates completely quiet.
        val activeChannel = NotificationChannel(
            CHANNEL_ACTIVE_TRANSFERS,
            "Active Transfers",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Quiet ongoing progress for encrypted backups and downloads."
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }

        val alertsChannel = NotificationChannel(
            CHANNEL_TRANSFER_ALERTS,
            "Backup & Download Alerts",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Completion and error alerts for backups and downloads."
        }

        manager.createNotificationChannel(activeChannel)
        manager.createNotificationChannel(alertsChannel)
    }

    /**
     * Runs a backup cycle (manual or background) while posting throttled progress notifications,
     * Pause/Cancel actions, and privacy-safe completion/failure alerts.
     */
    suspend fun runBackupWithNotifications(
        context: Context,
        runner: suspend (onProgress: suspend (UploadProgressUpdate) -> Unit) -> CipherSiloResult<BackupCycleReport>
    ): CipherSiloResult<BackupCycleReport> {
        ensureChannels(context)
        val progressThrottle = NotificationProgressThrottle()
        val initial = buildUploadScanningNotification(context)
        notifySafely(context, UPLOAD_PROGRESS_ID, initial)
        return try {
            val result = runner { update ->
                val notification = if (update.indeterminate || update.totalItems <= 0) {
                    if (progressThrottle.shouldEmit("scan:${update.phase}", 0, force = false)) {
                        buildUploadScanningNotification(context, update.phase)
                    } else {
                        null
                    }
                } else {
                    val pct = NotificationPolicy.computePercent(update.bytesTransferred, update.totalBytes)
                    val key = "${update.itemIndex}/${update.totalItems}:${update.displayName}"
                    if (progressThrottle.shouldEmit(key, pct)) {
                        buildUploadProgressNotification(
                            context = context,
                            currentIndex = update.itemIndex,
                            totalItems = update.totalItems,
                            displayName = update.displayName,
                            bytesTransferred = update.bytesTransferred,
                            totalBytes = update.totalBytes
                        )
                    } else {
                        null
                    }
                }
                if (notification != null) {
                    notifySafely(context, UPLOAD_PROGRESS_ID, notification)
                }
            }
            when (result) {
                is CipherSiloResult.Success -> {
                    val report = result.value
                    if (!report.wasPaused) {
                        if (report.failedCount > 0) {
                            notifyBackupFailed(context, report.failedCount, errorSummary = null)
                        } else if (NotificationPolicy.shouldPostBackupCompletionAlert(report.uploadedCount, report.failedCount)) {
                            notifyBackupComplete(context, report.uploadedCount)
                        }
                    }
                }
                is CipherSiloResult.Failure -> {
                    val err = result.error
                    if (err !is CipherSiloError.SyncError.SyncAlreadyRunning &&
                        err !is CipherSiloError.NetworkError.ConstraintNotMet
                    ) {
                        notifyBackupFailed(context, failedCount = 1, errorSummary = err.message)
                    }
                }
            }
            result
        } finally {
            cancelSafely(context, UPLOAD_PROGRESS_ID)
        }
    }

    fun canPostNotifications(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun notifySafely(context: Context, notificationId: Int, notification: Notification) {
        if (!canPostNotifications(context)) return
        ensureChannels(context)
        try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        } catch (_: SecurityException) {
            // Permission revoked concurrently — ignore safely.
        }
    }

    fun cancelSafely(context: Context, notificationId: Int) {
        runCatching {
            NotificationManagerCompat.from(context).cancel(notificationId)
        }
    }

    fun toForegroundInfo(notificationId: Int, notification: Notification): ForegroundInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, notification)
        }

    fun buildUploadScanningNotification(
        context: Context,
        phaseText: String = "Scanning and encrypting changes..."
    ): Notification {
        ensureChannels(context)
        val publicVersion = buildPublicNotification(
            context = context,
            channelId = CHANNEL_ACTIVE_TRANSFERS,
            title = NotificationPolicy.publicProgressTitle(),
            text = NotificationPolicy.publicUploadProgressText(),
            ongoing = true
        )
        return NotificationCompat.Builder(context, CHANNEL_ACTIVE_TRANSFERS)
            .setSmallIcon(R.drawable.ic_stat_ciphersilo)
            .setContentTitle("Backing up files")
            .setContentText(phaseText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(0, 0, true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(appLaunchPendingIntent(context, REQUEST_CODE_OPEN_APP_UPLOAD))
            .addAction(
                0,
                "Pause",
                actionPendingIntent(context, TransferNotificationActionReceiver.ACTION_PAUSE_BACKUP, 501)
            )
            .addAction(
                0,
                "Cancel",
                actionPendingIntent(context, TransferNotificationActionReceiver.ACTION_CANCEL_BACKUP, 502)
            )
            .build()
    }

    fun buildUploadProgressNotification(
        context: Context,
        currentIndex: Int,
        totalItems: Int,
        displayName: String,
        bytesTransferred: Long,
        totalBytes: Long
    ): Notification {
        ensureChannels(context)
        val safeTotal = totalItems.coerceAtLeast(1)
        val safeIndex = currentIndex.coerceIn(1, safeTotal)
        val percent = NotificationPolicy.computePercent(bytesTransferred, totalBytes)
        val label = displayName.ifBlank { "Encrypted file" }
        val text = if (totalBytes > 0L) "$label • $percent%" else label

        val publicVersion = buildPublicNotification(
            context = context,
            channelId = CHANNEL_ACTIVE_TRANSFERS,
            title = NotificationPolicy.publicProgressTitle(),
            text = NotificationPolicy.publicUploadProgressText(),
            ongoing = true
        )
        return NotificationCompat.Builder(context, CHANNEL_ACTIVE_TRANSFERS)
            .setSmallIcon(R.drawable.ic_stat_ciphersilo)
            .setContentTitle("Backing up $safeIndex / $safeTotal files")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(100, percent, totalBytes <= 0L)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(appLaunchPendingIntent(context, REQUEST_CODE_OPEN_APP_UPLOAD))
            .addAction(
                0,
                "Pause",
                actionPendingIntent(context, TransferNotificationActionReceiver.ACTION_PAUSE_BACKUP, 501)
            )
            .addAction(
                0,
                "Cancel",
                actionPendingIntent(context, TransferNotificationActionReceiver.ACTION_CANCEL_BACKUP, 502)
            )
            .build()
    }

    fun buildDownloadProgressNotification(
        context: Context,
        displayName: String,
        bytesTransferred: Long,
        totalBytes: Long,
        indeterminate: Boolean = false
    ): Notification {
        ensureChannels(context)
        val label = displayName.ifBlank { "file" }
        val percent = NotificationPolicy.computePercent(bytesTransferred, totalBytes)
        val detail = if (!indeterminate && totalBytes > 0L) {
            "${NotificationPolicy.formatBytes(bytesTransferred)} / ${NotificationPolicy.formatBytes(totalBytes)} • $percent%"
        } else {
            "Decrypting and saving to device..."
        }
        val publicVersion = buildPublicNotification(
            context = context,
            channelId = CHANNEL_ACTIVE_TRANSFERS,
            title = NotificationPolicy.publicProgressTitle(),
            text = NotificationPolicy.publicDownloadProgressText(),
            ongoing = true
        )
        return NotificationCompat.Builder(context, CHANNEL_ACTIVE_TRANSFERS)
            .setSmallIcon(R.drawable.ic_stat_ciphersilo)
            .setContentTitle("Downloading $label")
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(if (indeterminate || totalBytes <= 0L) 0 else 100, percent, indeterminate || totalBytes <= 0L)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(appLaunchPendingIntent(context, REQUEST_CODE_OPEN_APP_DOWNLOAD))
            .addAction(
                0,
                "Pause",
                actionPendingIntent(context, TransferNotificationActionReceiver.ACTION_PAUSE_DOWNLOAD, 503)
            )
            .addAction(
                0,
                "Cancel",
                actionPendingIntent(context, TransferNotificationActionReceiver.ACTION_CANCEL_DOWNLOAD, 504)
            )
            .build()
    }

    fun notifyBackupComplete(context: Context, uploadedCount: Int) {
        if (!NotificationPolicy.shouldPostBackupCompletionAlert(uploadedCount, failedCount = 0)) return
        val noun = if (uploadedCount == 1) "file" else "files"
        val publicVersion = buildPublicNotification(
            context = context,
            channelId = CHANNEL_TRANSFER_ALERTS,
            title = NotificationPolicy.publicProgressTitle(),
            text = NotificationPolicy.publicBackupCompleteText(),
            ongoing = false
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_TRANSFER_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_ciphersilo)
            .setContentTitle("Backup complete")
            .setContentText("Uploaded $uploadedCount encrypted $noun to your bucket.")
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(appLaunchPendingIntent(context, REQUEST_CODE_OPEN_APP_UPLOAD_ALERT))
            .build()
        notifySafely(context, UPLOAD_ALERT_ID, notification)
    }

    fun notifyBackupFailed(context: Context, failedCount: Int, errorSummary: String?) {
        val text = when {
            !errorSummary.isNullOrBlank() -> errorSummary.take(120)
            failedCount > 0 -> "$failedCount file(s) could not be backed up. Tap to review."
            else -> "Could not complete backup. Tap to review."
        }
        val publicVersion = buildPublicNotification(
            context = context,
            channelId = CHANNEL_TRANSFER_ALERTS,
            title = NotificationPolicy.publicProgressTitle(),
            text = NotificationPolicy.publicBackupErrorText(),
            ongoing = false
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_TRANSFER_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_ciphersilo)
            .setContentTitle("Backup finished with errors")
            .setContentText(text)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(appLaunchPendingIntent(context, REQUEST_CODE_OPEN_APP_UPLOAD_ALERT))
            .build()
        notifySafely(context, UPLOAD_ALERT_ID, notification)
    }

    fun notifyDownloadComplete(
        context: Context,
        completedCount: Int,
        lastDisplayName: String?,
        lastMimeType: String?,
        lastExportedUri: String?
    ) {
        if (completedCount <= 0) return
        val isSingle = completedCount == 1
        val title = if (isSingle) "Download complete" else "Downloads complete"
        val text = if (isSingle && !lastDisplayName.isNullOrBlank()) {
            "Saved $lastDisplayName"
        } else {
            "Saved $completedCount files to your device"
        }
        val contentIntent = if (isSingle && !lastExportedUri.isNullOrBlank()) {
            openExportedFilePendingIntent(context, lastExportedUri, lastMimeType)
                ?: appLaunchPendingIntent(context, REQUEST_CODE_OPEN_APP_DOWNLOAD_ALERT)
        } else {
            appLaunchPendingIntent(context, REQUEST_CODE_OPEN_APP_DOWNLOAD_ALERT)
        }
        val publicVersion = buildPublicNotification(
            context = context,
            channelId = CHANNEL_TRANSFER_ALERTS,
            title = NotificationPolicy.publicProgressTitle(),
            text = NotificationPolicy.publicDownloadCompleteText(),
            ongoing = false
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_TRANSFER_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_ciphersilo)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(contentIntent)
            .build()
        notifySafely(context, DOWNLOAD_ALERT_ID, notification)
    }

    fun notifyDownloadFailed(context: Context, failedCount: Int, lastError: String?) {
        val text = when {
            !lastError.isNullOrBlank() -> lastError.take(120)
            failedCount > 0 -> "$failedCount download(s) failed. Tap to retry."
            else -> "Could not download file. Tap to retry."
        }
        val publicVersion = buildPublicNotification(
            context = context,
            channelId = CHANNEL_TRANSFER_ALERTS,
            title = NotificationPolicy.publicProgressTitle(),
            text = NotificationPolicy.publicDownloadErrorText(),
            ongoing = false
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_TRANSFER_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_ciphersilo)
            .setContentTitle("Download failed")
            .setContentText(text)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(appLaunchPendingIntent(context, REQUEST_CODE_OPEN_APP_DOWNLOAD_ALERT))
            .build()
        notifySafely(context, DOWNLOAD_ALERT_ID, notification)
    }

    private fun buildPublicNotification(
        context: Context,
        channelId: String,
        title: String,
        text: String,
        ongoing: Boolean
    ): Notification = NotificationCompat.Builder(context, channelId)
        .setSmallIcon(R.drawable.ic_stat_ciphersilo)
        .setContentTitle(title)
        .setContentText(text)
        .setOngoing(ongoing)
        .setSilent(ongoing)
        .build()

    private fun actionPendingIntent(context: Context, action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, TransferNotificationActionReceiver::class.java).apply {
            this.action = action
            setPackage(context.packageName)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, requestCode, intent, flags)
    }

    private fun appLaunchPendingIntent(context: Context, requestCode: Int): PendingIntent? {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        } ?: return null
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(context, requestCode, launchIntent, flags)
    }

    private fun openExportedFilePendingIntent(
        context: Context,
        exportedUri: String,
        mimeType: String?
    ): PendingIntent? = runCatching {
        val uri = Uri.parse(exportedUri)
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType?.takeIf { it.isNotBlank() } ?: "*/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (viewIntent.resolveActivity(context.packageManager) == null) {
            return@runCatching null
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        PendingIntent.getActivity(context, REQUEST_CODE_VIEW_DOWNLOAD, viewIntent, flags)
    }.getOrNull()

    private const val REQUEST_CODE_OPEN_APP_UPLOAD = 601
    private const val REQUEST_CODE_OPEN_APP_DOWNLOAD = 602
    private const val REQUEST_CODE_OPEN_APP_UPLOAD_ALERT = 603
    private const val REQUEST_CODE_OPEN_APP_DOWNLOAD_ALERT = 604
    private const val REQUEST_CODE_VIEW_DOWNLOAD = 605
}
