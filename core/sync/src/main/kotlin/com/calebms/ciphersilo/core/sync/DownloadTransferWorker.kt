package com.calebms.ciphersilo.core.sync

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.calebms.ciphersilo.core.model.CipherSiloResult
import kotlinx.coroutines.CancellationException

/**
 * Runtime hook registered by `:app` to provide the active unlocked vault's immediate download
 * queue runner, completely independent of [BackupWorkerRegistry] and `syncPaused`.
 */
object DownloadWorkerRegistry {
    @Volatile
    var runner: (suspend (onProgress: suspend (DownloadProgressUpdate) -> Unit) -> CipherSiloResult<DownloadDrainReport>)? = null

    @Volatile
    var onWorkerStopped: (suspend () -> Unit)? = null

    @Volatile
    var onPauseAction: (suspend () -> Unit)? = null

    @Volatile
    var onCancelAction: (suspend () -> Unit)? = null
}

class DownloadTransferWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    private val progressThrottle = NotificationProgressThrottle()

    override suspend fun getForegroundInfo(): ForegroundInfo {
        CipherSiloNotificationHelper.ensureChannels(applicationContext)
        val notification = CipherSiloNotificationHelper.buildDownloadProgressNotification(
            context = applicationContext,
            displayName = "file",
            bytesTransferred = 0L,
            totalBytes = 0L,
            indeterminate = true
        )
        return CipherSiloNotificationHelper.toForegroundInfo(NOTIFICATION_ID, notification)
    }

    override suspend fun doWork(): Result {
        val activeRunner = DownloadWorkerRegistry.runner ?: return Result.success()
        CipherSiloNotificationHelper.ensureChannels(applicationContext)
        val initialNotification = CipherSiloNotificationHelper.buildDownloadProgressNotification(
            context = applicationContext,
            displayName = "file",
            bytesTransferred = 0L,
            totalBytes = 0L,
            indeterminate = true
        )
        val isForeground = trySetForeground(initialNotification)
        if (!isForeground) {
            CipherSiloNotificationHelper.notifySafely(applicationContext, NOTIFICATION_ID, initialNotification)
        }

        return try {
            val result = activeRunner { update ->
                val pct = NotificationPolicy.computePercent(update.bytesTransferred, update.totalBytes)
                if (progressThrottle.shouldEmit(update.displayName, pct)) {
                    val notification = CipherSiloNotificationHelper.buildDownloadProgressNotification(
                        context = applicationContext,
                        displayName = update.displayName,
                        bytesTransferred = update.bytesTransferred,
                        totalBytes = update.totalBytes,
                        indeterminate = update.indeterminate
                    )
                    CipherSiloNotificationHelper.notifySafely(applicationContext, NOTIFICATION_ID, notification)
                }
            }

            when (result) {
                is CipherSiloResult.Success -> {
                    val report = result.value
                    if (report.completedCount > 0) {
                        CipherSiloNotificationHelper.notifyDownloadComplete(
                            context = applicationContext,
                            completedCount = report.completedCount,
                            lastDisplayName = report.lastDisplayName,
                            lastMimeType = report.lastMimeType,
                            lastExportedUri = report.lastExportedUri
                        )
                    }
                    if (report.failedCount > 0) {
                        CipherSiloNotificationHelper.notifyDownloadFailed(
                            context = applicationContext,
                            failedCount = report.failedCount,
                            lastError = report.lastError
                        )
                    }
                    Result.success()
                }
                is CipherSiloResult.Failure -> {
                    CipherSiloNotificationHelper.notifyDownloadFailed(
                        context = applicationContext,
                        failedCount = 1,
                        lastError = result.error.message
                    )
                    Result.retry()
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } finally {
            CipherSiloNotificationHelper.cancelSafely(applicationContext, NOTIFICATION_ID)
            runCatching { DownloadWorkerRegistry.onWorkerStopped?.invoke() }
        }
    }

    private suspend fun trySetForeground(notification: android.app.Notification): Boolean {
        return try {
            setForeground(CipherSiloNotificationHelper.toForegroundInfo(NOTIFICATION_ID, notification))
            true
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: IllegalStateException) {
            false
        } catch (t: Throwable) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && t is ForegroundServiceStartNotAllowedException) {
                return false
            }
            if (t is CancellationException) throw t
            false
        }
    }

    companion object {
        const val NOTIFICATION_ID = CipherSiloNotificationHelper.DOWNLOAD_PROGRESS_ID
    }
}
