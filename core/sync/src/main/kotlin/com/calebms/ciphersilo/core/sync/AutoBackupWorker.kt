package com.calebms.ciphersilo.core.sync

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.os.Build
import androidx.work.BackoffPolicy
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
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.NetworkConstraint
import com.calebms.ciphersilo.core.model.SyncPreferences
import com.calebms.ciphersilo.core.storage.isTransientRetryable
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

enum class AutoBackupWorkerOutcome {
    SUCCESS,
    RETRY,
    FAILURE
}

/**
 * Pure JVM-testable policy mapping a backup cycle outcome to WorkManager's result:
 * - Transient network/5xx/429 errors -> [AutoBackupWorkerOutcome.RETRY]
 * - Already running or constraint unmet -> [AutoBackupWorkerOutcome.SUCCESS]
 * - Permanent auth/bucket/crypto errors -> [AutoBackupWorkerOutcome.FAILURE]
 */
fun classifyAutoBackupWorkerOutcome(result: CipherSiloResult<BackupCycleReport>): AutoBackupWorkerOutcome =
    when (result) {
        is CipherSiloResult.Success -> {
            val report = result.value
            if (!report.wasPaused && report.failedCount > 0 && report.hasTransientFailure) {
                AutoBackupWorkerOutcome.RETRY
            } else {
                AutoBackupWorkerOutcome.SUCCESS
            }
        }
        is CipherSiloResult.Failure -> {
            val err = result.error
            when {
                err is CipherSiloError.SyncError.SyncAlreadyRunning -> AutoBackupWorkerOutcome.SUCCESS
                err is CipherSiloError.NetworkError.ConstraintNotMet -> AutoBackupWorkerOutcome.SUCCESS
                isTransientRetryable(err) -> AutoBackupWorkerOutcome.RETRY
                else -> AutoBackupWorkerOutcome.FAILURE
            }
        }
    }

/**
 * Runtime hook registered by `:app` to provide the active unlocked vault's backup runner
 * to WorkManager without coupling `:core:sync` to `:app`.
 */
object BackupWorkerRegistry {
    @Volatile
    var runner: (suspend (onProgress: suspend (UploadProgressUpdate) -> Unit) -> CipherSiloResult<BackupCycleReport>)? = null

    @Volatile
    var onWorkerStopped: (suspend () -> Unit)? = null

    @Volatile
    var onPauseAction: (suspend () -> Unit)? = null

    @Volatile
    var onCancelAction: (suspend () -> Unit)? = null

    @Volatile
    var onBackgroundCheckStarted: ((epochMs: Long) -> Unit)? = null
}

class AutoBackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    private val progressThrottle = NotificationProgressThrottle()

    override suspend fun getForegroundInfo(): ForegroundInfo {
        CipherSiloNotificationHelper.ensureChannels(applicationContext)
        val notification = CipherSiloNotificationHelper.buildUploadScanningNotification(applicationContext)
        return CipherSiloNotificationHelper.toForegroundInfo(NOTIFICATION_ID, notification)
    }

    override suspend fun doWork(): Result {
        val checkedAtEpochMs = System.currentTimeMillis()
        runCatching {
            applicationContext
                .getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_BACKGROUND_CHECK_AT, checkedAtEpochMs)
                .apply()
        }
        BackupWorkerRegistry.onBackgroundCheckStarted?.invoke(checkedAtEpochMs)

        val activeRunner = BackupWorkerRegistry.runner ?: return Result.success()
        CipherSiloNotificationHelper.ensureChannels(applicationContext)
        val initialNotification = CipherSiloNotificationHelper.buildUploadScanningNotification(applicationContext)
        val isForeground = trySetForeground(initialNotification)
        if (!isForeground) {
            CipherSiloNotificationHelper.notifySafely(applicationContext, NOTIFICATION_ID, initialNotification)
        }

        return try {
            val result = activeRunner { update ->
                val notification = if (update.indeterminate || update.totalItems <= 0) {
                    if (progressThrottle.shouldEmit("scan:${update.phase}", 0, force = false)) {
                        CipherSiloNotificationHelper.buildUploadScanningNotification(applicationContext, update.phase)
                    } else {
                        null
                    }
                } else {
                    val pct = NotificationPolicy.computePercent(update.bytesTransferred, update.totalBytes)
                    val key = "${update.itemIndex}/${update.totalItems}:${update.displayName}"
                    if (progressThrottle.shouldEmit(key, pct)) {
                        CipherSiloNotificationHelper.buildUploadProgressNotification(
                            context = applicationContext,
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
                    CipherSiloNotificationHelper.notifySafely(applicationContext, NOTIFICATION_ID, notification)
                }
            }

            when (classifyAutoBackupWorkerOutcome(result)) {
                AutoBackupWorkerOutcome.SUCCESS -> {
                    if (result is CipherSiloResult.Success) {
                        val report = result.value
                        if (!report.wasPaused) {
                            if (report.failedCount > 0) {
                                CipherSiloNotificationHelper.notifyBackupFailed(
                                    context = applicationContext,
                                    failedCount = report.failedCount,
                                    errorSummary = null
                                )
                            } else if (NotificationPolicy.shouldPostBackupCompletionAlert(report.uploadedCount, report.failedCount)) {
                                CipherSiloNotificationHelper.notifyBackupComplete(
                                    context = applicationContext,
                                    uploadedCount = report.uploadedCount
                                )
                            }
                        }
                    }
                    Result.success()
                }
                AutoBackupWorkerOutcome.RETRY -> {
                    Result.retry()
                }
                AutoBackupWorkerOutcome.FAILURE -> {
                    if (result is CipherSiloResult.Failure) {
                        val err = result.error
                        if (err !is CipherSiloError.AuthError.VaultLocked) {
                            CipherSiloNotificationHelper.notifyBackupFailed(
                                context = applicationContext,
                                failedCount = 1,
                                errorSummary = err.message
                            )
                        }
                    }
                    Result.failure()
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } finally {
            CipherSiloNotificationHelper.cancelSafely(applicationContext, NOTIFICATION_ID)
            runCatching { BackupWorkerRegistry.onWorkerStopped?.invoke() }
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
        const val CHANNEL_ID = CipherSiloNotificationHelper.CHANNEL_ACTIVE_TRANSFERS
        const val NOTIFICATION_ID = CipherSiloNotificationHelper.UPLOAD_PROGRESS_ID
        const val UI_PREFS_NAME = "ciphersilo_ui_prefs"
        const val KEY_LAST_BACKGROUND_CHECK_AT = "last_background_check_at"
    }
}

class BackupWorkScheduler(
    private val workManager: WorkManager
) {
    fun applySchedule(prefs: SyncPreferences, replaceExisting: Boolean = false) {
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
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15L, TimeUnit.MINUTES)
            .build()
        workManager.enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            if (replaceExisting) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    fun enqueueImmediateSync(prefs: SyncPreferences) {
        val request = OneTimeWorkRequestBuilder<AutoBackupWorker>()
            .setConstraints(buildConstraints(prefs))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15L, TimeUnit.MINUTES)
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
