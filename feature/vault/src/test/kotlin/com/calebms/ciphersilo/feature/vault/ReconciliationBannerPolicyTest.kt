package com.calebms.ciphersilo.feature.vault

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconciliationBannerPolicyTest {

    @Test
    fun bannerRespectsPersistentDismissalAndHidesWhenNoCloudOnlyFiles() {
        // Not dismissed, has CLOUD_ONLY files -> show.
        assertTrue(
            shouldShowReconciliationBanner(
                isDismissed = false,
                cloudOnlyCount = 3,
                isReconciling = false
            )
        )

        // Not dismissed, zero CLOUD_ONLY files -> hide automatically.
        assertFalse(
            shouldShowReconciliationBanner(
                isDismissed = false,
                cloudOnlyCount = 0,
                isReconciling = false
            )
        )

        // Dismissed -> stays permanently hidden even when CLOUD_ONLY files exist.
        assertFalse(
            shouldShowReconciliationBanner(
                isDismissed = true,
                cloudOnlyCount = 12,
                isReconciling = false
            )
        )

        // Active reconciliation progress stays visible while running.
        assertTrue(
            shouldShowReconciliationBanner(
                isDismissed = true,
                cloudOnlyCount = 5,
                isReconciling = true
            )
        )
    }
}
