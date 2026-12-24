package com.calebms.ciphersilo.feature.rules

import com.calebms.ciphersilo.core.model.DeviceProfile
import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectedDevicesHelpersTest {

    private fun device(id: String, lastSync: Long) = DeviceProfile(
        deviceId = id,
        friendlyName = "Phone $id",
        appVersion = "1.0.1",
        lastSyncEpochMs = lastSync
    )

    @Test
    fun sortConnectedDevicesPinsThisDeviceFirstAndSortsRemainingByLastActiveDescWithTieBreaker() {
        val devices = listOf(
            device("dev-old", 1_000L),
            device("dev-tie-b", 5_000L),
            device("dev-local", 500L),
            device("dev-tie-a", 5_000L),
            device("dev-new", 9_000L)
        )

        val sorted = sortConnectedDevices(devices, localDeviceId = "dev-local")
        assertEquals(
            listOf("dev-local", "dev-new", "dev-tie-a", "dev-tie-b", "dev-old"),
            sorted.map { it.deviceId }
        )
    }

    @Test
    fun formatShortDeviceIdStripsHyphensAndReturnsLast4LowercaseChars() {
        assertEquals("a93f", formatShortDeviceId("12345678-1234-5678-90AB-CDEF0000A93F"))
        assertEquals("9f12", formatShortDeviceId("9F-12"))
        assertEquals("----", formatShortDeviceId("---"))
    }

    @Test
    fun formatCompactRelativeActivityFormatsJustNowMinutesHoursAndDays() {
        val now = 10_000_000_000L
        assertEquals("Activity unknown", formatCompactRelativeActivity(0L, now))
        assertEquals("Active just now", formatCompactRelativeActivity(now - 30_000L, now))
        assertEquals("Active 2m ago", formatCompactRelativeActivity(now - 2L * 60_000L, now))
        assertEquals("Active 5h ago", formatCompactRelativeActivity(now - 5L * 3_600_000L, now))
        assertEquals("Active 3d ago", formatCompactRelativeActivity(now - 3L * 86_400_000L, now))
    }
}
