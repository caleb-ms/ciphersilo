package com.calebms.ciphersilo.core.sync

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.NetworkConstraint
import com.calebms.ciphersilo.core.model.SyncPreferences

data class DeviceSyncEnvironment(
    val hasInternet: Boolean,
    val isMetered: Boolean,
    val isCharging: Boolean
)

/**
 * Pure, JVM-testable pre-flight evaluator for manual and scheduled backup cycles.
 *
 * - Missing internet connection is NEVER bypassed.
 * - `Wi-Fi only` on a metered network and `Require charging` while unplugged return
 *   [CipherSiloError.NetworkError.ConstraintNotMet] with `canOverrideOnce = true`
 *   so the UI can offer a one-shot "Sync once anyway" action.
 */
fun evaluateSyncPreFlightConstraints(
    prefs: SyncPreferences,
    env: DeviceSyncEnvironment,
    ignoreConstraints: Boolean = false
): CipherSiloError.NetworkError? {
    if (!env.hasInternet) {
        return CipherSiloError.NetworkError.Offline(
            "No internet connection. Check Wi-Fi or mobile data and try again."
        )
    }
    if (!ignoreConstraints && prefs.networkConstraint == NetworkConstraint.WIFI_ONLY && env.isMetered) {
        return CipherSiloError.NetworkError.ConstraintNotMet(
            message = "Wi-Fi only mode is enabled. Connect to Wi-Fi or turn off Wi-Fi only in Backup Rules to sync using mobile data.",
            canOverrideOnce = true
        )
    }
    if (!ignoreConstraints && prefs.requireCharging && !env.isCharging) {
        return CipherSiloError.NetworkError.ConstraintNotMet(
            message = "Please plug in your device, or turn off Require charging in Backup Rules.",
            canOverrideOnce = true
        )
    }
    return null
}

/**
 * Extension of [PreflightConstraintChecker] supporting one-time user overrides
 * for bypassable constraints (`Wi-Fi only`, `Require charging`).
 */
interface OverrideableConstraintChecker : PreflightConstraintChecker {
    fun check(prefs: SyncPreferences, ignoreConstraints: Boolean): CipherSiloError?
    override fun check(prefs: SyncPreferences): CipherSiloError? = check(prefs, ignoreConstraints = false)
}

class AndroidSyncConstraintChecker(
    private val context: Context
) : OverrideableConstraintChecker {

    override fun check(prefs: SyncPreferences, ignoreConstraints: Boolean): CipherSiloError? =
        evaluateSyncPreFlightConstraints(
            prefs = prefs,
            env = readDeviceSyncEnvironment(context),
            ignoreConstraints = ignoreConstraints
        )

    companion object {
        fun readDeviceSyncEnvironment(context: Context): DeviceSyncEnvironment {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val activeNetwork = cm?.activeNetwork
            val caps = activeNetwork?.let { cm.getNetworkCapabilities(it) }
            val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            val isMetered = if (hasInternet) {
                cm.isActiveNetworkMetered || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            } else {
                false
            }
            val isCharging = isDeviceCharging(context)
            return DeviceSyncEnvironment(
                hasInternet = hasInternet,
                isMetered = isMetered,
                isCharging = isCharging
            )
        }

        fun isActiveNetworkMetered(context: Context): Boolean {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val activeNetwork = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(activeNetwork) ?: return cm.isActiveNetworkMetered
            return cm.isActiveNetworkMetered || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }

        private fun isDeviceCharging(context: Context): Boolean {
            val batteryStatus = runCatching {
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }.getOrNull()
            if (batteryStatus != null) {
                val plugged = batteryStatus.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                val status = batteryStatus.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                if (plugged != 0 ||
                    status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                ) {
                    return true
                }
            }
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            return bm?.isCharging == true
        }
    }
}
