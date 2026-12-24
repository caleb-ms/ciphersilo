package com.calebms.ciphersilo

import com.calebms.ciphersilo.core.model.UsageSummary
import com.calebms.ciphersilo.core.model.UsageTimeframe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppBuildAndReportTest {

    @Test
    fun redactedUsageReportContainsAggregatesAndZeroSecrets() {
        val summary = UsageSummary(
            timeframe = UsageTimeframe.ALL_TIME,
            totalVaultPlainBytes = 10_000L,
            totalVaultEncryptedBytes = 10_064L,
            totalFiles = 4L,
            classAOps = 12L,
            classBOps = 30L,
            freeOps = 3L,
            bytesUploaded = 20_000L,
            bytesDownloaded = 5_000L
        )

        val report = formatRedactedUsageReport(
            summary = summary,
            flavor = BuildConfig.DISTRIBUTION_FLAVOR,
            versionName = BuildConfig.VERSION_NAME
        )

        assertTrue(report.isNotBlank())
        assertTrue(report.contains("Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.DISTRIBUTION_FLAVOR})"))
        assertTrue(report.contains("Timeframe: ALL_TIME"))
        assertTrue(report.contains("Requests Total: 45"))
        assertTrue(report.contains("Class A Ops: 12"))
        assertTrue(report.contains("Class B Ops: 30"))
        assertTrue(report.contains("Free Ops: 3"))
        assertTrue(report.contains("Bytes Uploaded: 20000"))
        assertTrue(report.contains("Bytes Downloaded: 5000"))

        val lower = report.lowercase()
        assertFalse(lower.contains("secret"))
        assertFalse(lower.contains("accesskey"))
        assertFalse(lower.contains("passphrase"))
        assertFalse(lower.contains("mnemonic"))
        assertFalse(lower.contains("endpoint"))
        assertFalse(lower.contains("bucket"))
    }

    @Test
    fun flavorBuildConfigFlagsMatchDistributionFlavor() {
        when (BuildConfig.DISTRIBUTION_FLAVOR) {
            "foss" -> {
                assertTrue(BuildConfig.IS_FOSS)
                assertTrue(BuildConfig.ALLOW_ALL_FILES_ACCESS)
            }
            "play" -> {
                assertFalse(BuildConfig.IS_FOSS)
                assertFalse(BuildConfig.ALLOW_ALL_FILES_ACCESS)
            }
            else -> error("Unexpected DISTRIBUTION_FLAVOR: ${BuildConfig.DISTRIBUTION_FLAVOR}")
        }
        assertTrue(BuildConfig.VERSION_NAME.startsWith("1.0.1"))
    }
}
