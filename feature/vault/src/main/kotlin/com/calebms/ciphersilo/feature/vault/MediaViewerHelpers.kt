package com.calebms.ciphersilo.feature.vault

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowCompat

internal fun isMeteredNetwork(context: Context): Boolean = runCatching {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    cm?.isActiveNetworkMetered ?: false
}.getOrDefault(false)

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Applies system-bar icon contrast and optional `FLAG_SECURE` strictly while an in-app media or
 * document viewer is open, restoring the app's normal window state on exit.
 */
@Composable
internal fun MediaViewerWindowEffects(
    flagSecureEnabled: Boolean,
    restoreLightSystemBars: Boolean,
    darkSystemBars: Boolean = true
) {
    val context = LocalContext.current
    DisposableEffect(context, flagSecureEnabled, restoreLightSystemBars, darkSystemBars) {
        val window = context.findActivity()?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }

        controller?.isAppearanceLightStatusBars = !darkSystemBars
        controller?.isAppearanceLightNavigationBars = !darkSystemBars

        val alreadySecure = window != null &&
            (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        if (flagSecureEnabled && window != null && !alreadySecure) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }

        onDispose {
            controller?.isAppearanceLightStatusBars = restoreLightSystemBars
            controller?.isAppearanceLightNavigationBars = restoreLightSystemBars
            if (flagSecureEnabled && window != null && !alreadySecure) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }
}
