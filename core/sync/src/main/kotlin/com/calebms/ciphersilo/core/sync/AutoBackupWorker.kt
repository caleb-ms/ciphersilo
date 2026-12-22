package com.calebms.ciphersilo.core.sync

import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.NetworkConstraint
import com.calebms.ciphersilo.core.model.SyncPreferences
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * Runtime hook registered by `:app` to provide the active unlocked vault's backup runner
 * to WorkManager without coupling `:core:sync` to `:app`.
 */
object BackupWorkerRegistry {
    @Volatile
    var runner: (suspend () -> CipherSiloResult<BackupCycleReport>)? = null

    @Volatile
    var onWorkerStopped: (suspend () -> Unit)? = null
}

class AutoBackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo =
        createForegroundInfo("Encrypting & syncing backups...")

    override suspend fun doWork(): Result {
        val activeRunner = BackupWorkerRegistry.runner ?: return Result.success()
        trySetForeground()
        return try {
            when (activeRunner()) {
                is CipherSiloResult.Success -> Result.success()
                is CipherSiloResult.Failure -> Result.retry()
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } finally {
            runCatching { BackupWorkerRegistry.onWorkerStopped?.invoke() }
        }
    }

    private suspend fun trySetForeground() {
        try {
            setForeground(getForegroundInfo())
        } catch (_: SecurityException) {
            // Gracefully fall back to non-foreground WorkManager execution.
        } catch (_: IllegalArgumentException) {
            // Guard against OEM / API 36 foregroundServiceType mismatch.
        } catch (_: IllegalStateException) {
            // Worker may not be allowed to enter foreground from background state.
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
                CHANNEL_ID,
                "CipherSilo Sync",
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle("CipherSilo Backup")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val CHANNEL_ID = "ciphersilo_sync"
        const val NOTIFICATION_ID = 41001
    }
}

class BackupWorkScheduler(
    private val workManager: WorkManager
) {
    fun applySchedule(prefs: SyncPreferences) {
        val interval = prefs.periodicIntervalMinutes
        if (interval == null || interval <= 0L) {
            workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
            return
        }
        val constraints = buildConstraints(prefs)
        val request = PeriodicWorkRequestBuilder<AutoBackupWorker>(
            interval.coerceAtLeast(15L),
            TimeUnit.MINUTES
        )
            .setConstraints(constraints)
            .build()
        workManager.enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }

    fun enqueueImmediateSync(prefs: SyncPreferences) {
        val request = OneTimeWorkRequestBuilder<AutoBackupWorker>()
            .setConstraints(buildConstraints(prefs))
            .build()
        workManager.enqueueUniqueWork(
            IMMEDIATE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    /**
     * Schedules user-initiated downloads on a dedicated queue strictly requiring
     * `NetworkType.CONNECTED` — never blocked by `WIFI_ONLY`, `requiresCharging`, or `syncPaused`.
     */
    fun enqueueDownloads() {
        val request = OneTimeWorkRequestBuilder<DownloadTransferWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()
        workManager.enqueueUniqueWork(
            DOWNLOAD_WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        )
    }

    fun cancelImmediateSync() {
        workManager.cancelUniqueWork(IMMEDIATE_WORK_NAME)
    }

    fun cancelAll() {
        workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
        workManager.cancelUniqueWork(IMMEDIATE_WORK_NAME)
    }

    private fun buildConstraints(prefs: SyncPreferences): Constraints =
        Constraints.Builder()
            .setRequiredNetworkType(
                when (prefs.networkConstraint) {
                    NetworkConstraint.WIFI_ONLY -> NetworkType.UNMETERED
                    NetworkConstraint.WIFI_AND_MOBILE -> NetworkType.CONNECTED
                }
            )
            .setRequiresCharging(prefs.requireCharging)
            .build()

    companion object {
        const val PERIODIC_WORK_NAME = "ciphersilo_periodic_backup"
        const val IMMEDIATE_WORK_NAME = "ciphersilo_immediate_backup"
        const val DOWNLOAD_WORK_NAME = "ciphersilo_downloads"
    }
}
