package com.calebms.ciphersilo.core.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Non-exported receiver handling Pause / Cancel action buttons directly from transfer notifications.
 */
class TransferNotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (action) {
                    ACTION_PAUSE_BACKUP -> {
                        CipherSiloNotificationHelper.cancelSafely(context, CipherSiloNotificationHelper.UPLOAD_PROGRESS_ID)
                        BackupWorkerRegistry.onPauseAction?.invoke()
                    }
                    ACTION_CANCEL_BACKUP -> {
                        CipherSiloNotificationHelper.cancelSafely(context, CipherSiloNotificationHelper.UPLOAD_PROGRESS_ID)
                        BackupWorkerRegistry.onCancelAction?.invoke()
                    }
                    ACTION_PAUSE_DOWNLOAD -> {
                        CipherSiloNotificationHelper.cancelSafely(context, CipherSiloNotificationHelper.DOWNLOAD_PROGRESS_ID)
                        DownloadWorkerRegistry.onPauseAction?.invoke()
                    }
                    ACTION_CANCEL_DOWNLOAD -> {
                        CipherSiloNotificationHelper.cancelSafely(context, CipherSiloNotificationHelper.DOWNLOAD_PROGRESS_ID)
                        DownloadWorkerRegistry.onCancelAction?.invoke()
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_PAUSE_BACKUP = "com.calebms.ciphersilo.action.PAUSE_BACKUP"
        const val ACTION_CANCEL_BACKUP = "com.calebms.ciphersilo.action.CANCEL_BACKUP"
        const val ACTION_PAUSE_DOWNLOAD = "com.calebms.ciphersilo.action.PAUSE_DOWNLOAD"
        const val ACTION_CANCEL_DOWNLOAD = "com.calebms.ciphersilo.action.CANCEL_DOWNLOAD"
    }
}
