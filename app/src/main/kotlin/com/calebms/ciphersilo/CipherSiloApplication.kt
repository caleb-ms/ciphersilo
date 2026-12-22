package com.calebms.ciphersilo

import android.app.Application
import com.calebms.ciphersilo.core.sync.CipherSiloNotificationHelper
import com.calebms.ciphersilo.core.sync.PreviewMediaCacheManager
import java.io.File

class CipherSiloApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        // Always wipe any leftover ephemeral decrypted previews on cold startup.
        PreviewMediaCacheManager.clearDirectoryContents(
            File(cacheDir, PreviewMediaCacheManager.PREVIEW_DIR_NAME)
        )
        CipherSiloNotificationHelper.ensureChannels(this)
        container = AppContainer(this)
    }
}
