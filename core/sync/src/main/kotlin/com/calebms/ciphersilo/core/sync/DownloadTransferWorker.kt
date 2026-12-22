package com.calebms.ciphersilo.core.sync

import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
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
    var runner: (suspend () -> CipherSiloResult<Int>)? = null

    @Volatile
    var onWorkerStopped: (suspend () -> Unit)? = null
}

class DownloadTransferWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo =
        createForegroundInfo("Downloading & decrypting files...")

    override suspend fun doWork(): Result {
        val activeRunner = DownloadWorkerRegistry.runner ?: return Result.success()
        trySetForeground()
        return try {
            when (activeRunner()) {
                is CipherSiloResult.Success -> Result.success()
                is CipherSiloResult.Failure -> Result.retry()
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } finally {
            runCatching { DownloadWorkerRegistry.onWorkerStopped?.invoke() }
        }
    }

    private suspend fun trySetForeground() {
        try {
            setForeground(getForegroundInfo())
        } catch (_: SecurityException) {
        } catch (_: IllegalArgumentException) {
        } catch (_: IllegalStateException) {
        } catch (t: Throwable) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && t is ForegroundServiceStartNotAllowedException) {
                return
            }
            if (t is CancellationException) throw t
        }
    }

    private fun createForegroundInfo(text: String): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                AutoBackupWorker.CHANNEL_ID,
                "CipherSilo Sync",
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(applicationContext, AutoBackupWorker.CHANNEL_ID)
            .setContentTitle("CipherSilo Downloads")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val NOTIFICATION_ID = 41002
    }
}
