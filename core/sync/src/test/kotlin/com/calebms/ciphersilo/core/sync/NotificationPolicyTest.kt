package com.calebms.ciphersilo.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPolicyTest {

    @Test
    fun throttleSuppressesRapidTinyUpdatesAndAllowsTimeOrPercentOrItemChange() {
        var nowMs = 1_000L
        val throttle = NotificationProgressThrottle(
            minIntervalMs = 800L,
            minPercentDelta = 2,
            clockMs = { nowMs }
        )

        // First emit for an item always passes.
        assertTrue(throttle.shouldEmit("1/3:photo.jpg", 10))

        // Too soon AND too small delta -> suppressed.
        nowMs = 1_200L
        assertFalse(throttle.shouldEmit("1/3:photo.jpg", 11))

        // Enough time elapsed, but percent delta < 2 -> suppressed.
        nowMs = 2_000L
        assertFalse(throttle.shouldEmit("1/3:photo.jpg", 11))

        // Enough delta, but not enough time elapsed -> suppressed.
        nowMs = 1_500L
        assertFalse(throttle.shouldEmit("1/3:photo.jpg", 15))

        // Both elapsed >= 800ms AND delta >= 2 -> allowed.
        nowMs = 1_900L
        assertTrue(throttle.shouldEmit("1/3:photo.jpg", 15))

        // Item change always passes immediately.
        nowMs = 1_950L
        assertTrue(throttle.shouldEmit("2/3:video.mp4", 0))

        // Terminal 100% passes immediately even before interval.
        nowMs = 2_000L
        assertTrue(throttle.shouldEmit("2/3:video.mp4", 100))
    }

    @Test
    fun backupCompletionAlertSuppressedForZeroUploadedFilesAndFailures() {
        assertFalse(NotificationPolicy.shouldPostBackupCompletionAlert(uploadedCount = 0, failedCount = 0))
        assertFalse(NotificationPolicy.shouldPostBackupCompletionAlert(uploadedCount = 2, failedCount = 1))
        assertFalse(NotificationPolicy.shouldPostBackupCompletionAlert(uploadedCount = 0, failedCount = 1))
        assertTrue(NotificationPolicy.shouldPostBackupCompletionAlert(uploadedCount = 1, failedCount = 0))
        assertTrue(NotificationPolicy.shouldPostBackupCompletionAlert(uploadedCount = 15, failedCount = 0))
    }

    @Test
    fun publicLockScreenStringsContainNoFilenamePlaceholdersOrSensitiveDetails() {
        val publicStrings = listOf(
            NotificationPolicy.publicProgressTitle(),
            NotificationPolicy.publicUploadProgressText(),
            NotificationPolicy.publicDownloadProgressText(),
            NotificationPolicy.publicBackupCompleteText(),
            NotificationPolicy.publicBackupErrorText(),
            NotificationPolicy.publicDownloadCompleteText(),
            NotificationPolicy.publicDownloadErrorText()
        )
        for (text in publicStrings) {
            assertFalse(text.contains(".jpg", ignoreCase = true))
            assertFalse(text.contains(".mp4", ignoreCase = true))
            assertFalse(text.contains("bucket", ignoreCase = true))
            assertTrue(text.isNotBlank())
        }
    }

    @Test
    fun formatBytesAndComputePercentHandleEdgeCases() {
        assertEquals(0, NotificationPolicy.computePercent(0L, 0L))
        assertEquals(50, NotificationPolicy.computePercent(5L, 10L))
        assertEquals(100, NotificationPolicy.computePercent(20L, 10L))
        assertEquals("0 B", NotificationPolicy.formatBytes(0L))
        assertEquals("512 B", NotificationPolicy.formatBytes(512L))
        assertEquals("1 KiB", NotificationPolicy.formatBytes(1024L))
        assertEquals("4.0 MiB", NotificationPolicy.formatBytes(4L * 1024L * 1024L))
        assertEquals("2.0 GiB", NotificationPolicy.formatBytes(2L * 1024L * 1024L * 1024L))
    }

    @Test
    fun activeChannelUsesV2IdDistinctFromLegacyChannels() {
        assertEquals("ciphersilo_active_transfers_v2", CipherSiloNotificationHelper.CHANNEL_ACTIVE_TRANSFERS)
        assertTrue(CipherSiloNotificationHelper.LEGACY_SYNC_CHANNEL_ID != CipherSiloNotificationHelper.CHANNEL_ACTIVE_TRANSFERS)
        assertTrue(CipherSiloNotificationHelper.LEGACY_ACTIVE_CHANNEL_ID != CipherSiloNotificationHelper.CHANNEL_ACTIVE_TRANSFERS)
        assertTrue(CipherSiloNotificationHelper.LEGACY_SYNC_CHANNEL_ID != CipherSiloNotificationHelper.CHANNEL_TRANSFER_ALERTS)
        assertTrue(CipherSiloNotificationHelper.LEGACY_ACTIVE_CHANNEL_ID != CipherSiloNotificationHelper.CHANNEL_TRANSFER_ALERTS)
    }
}
