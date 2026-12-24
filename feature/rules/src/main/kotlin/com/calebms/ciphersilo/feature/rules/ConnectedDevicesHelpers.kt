package com.calebms.ciphersilo.feature.rules

import com.calebms.ciphersilo.core.model.DeviceProfile

/**
 * Deterministic ordering for Connected Devices:
 * 1. Current device (`This device`) pinned first.
 * 2. All remaining devices sorted by `lastSyncEpochMs` descending, with `deviceId` as tie-breaker.
 */
fun sortConnectedDevices(
    devices: List<DeviceProfile>,
    localDeviceId: String
): List<DeviceProfile> = devices.sortedWith(
    compareByDescending<DeviceProfile> { localDeviceId.isNotBlank() && it.deviceId == localDeviceId }
        .thenByDescending { it.lastSyncEpochMs }
        .thenBy { it.deviceId }
)

/**
 * Short 4-character suffix derived from `deviceId` to distinguish identical phone models.
 */
fun formatShortDeviceId(deviceId: String): String =
    deviceId.replace("-", "").takeLast(4).lowercase().ifBlank { "----" }

/**
 * Compact relative activity text for Connected Devices rows.
 */
fun formatCompactRelativeActivity(
    epochMs: Long,
    nowEpochMs: Long = System.currentTimeMillis()
): String {
    if (epochMs <= 0L) return "Activity unknown"
    val diffMs = (nowEpochMs - epochMs).coerceAtLeast(0L)
    return when {
        diffMs < 60_000L -> "Active just now"
        diffMs < 3_600_000L -> "Active ${diffMs / 60_000L}m ago"
        diffMs < 86_400_000L -> "Active ${diffMs / 3_600_000L}h ago"
        else -> "Active ${diffMs / 86_400_000L}d ago"
    }
}
