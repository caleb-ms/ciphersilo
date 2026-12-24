package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.crypto.CipherSiloCryptoEngine
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.NetworkConstraint
import com.calebms.ciphersilo.core.model.SyncPreferences
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPreflightConstraintsTest {

    @Test
    fun wifiOnlyOnMeteredNetworkBlocksWithFriendlyMessageAndZeroNetworkCalls() = runTest {
        val prefs = SyncPreferences(networkConstraint = NetworkConstraint.WIFI_ONLY, requireCharging = false)
        val env = DeviceSyncEnvironment(hasInternet = true, isMetered = true, isCharging = false)

        val err = evaluateSyncPreFlightConstraints(prefs, env, ignoreConstraints = false)
        assertTrue(err is CipherSiloError.NetworkError.ConstraintNotMet)
        val constraintErr = err as CipherSiloError.NetworkError.ConstraintNotMet
        assertTrue(constraintErr.canOverrideOnce)
        assertEquals(
            "Wi-Fi only mode is enabled. Connect to Wi-Fi or turn off Wi-Fi only in Backup Rules to sync using mobile data.",
            constraintErr.message
        )

        // Verify BackupPipelineEngine makes ZERO S3 calls when pre-flight blocks.
        val storage = InMemoryStorageProvider()
        val crypto = CipherSiloCryptoEngine(TestSodiumPrimitives())
        val engine = BackupPipelineEngine(
            storage = storage,
            crypto = crypto,
            localStore = InMemoryVaultLocalStore(),
            mediaSource = object : LocalMediaSource {
                override suspend fun scanRule(rule: com.calebms.ciphersilo.core.model.BackupRule) = emptyList<LocalMediaCandidate>()
                override suspend fun exists(localUri: String) = false
                override fun openInputStream(localUri: String) = error("unused")
            },
            localDeviceId = "dev-1",
            deviceFriendlyName = "Test Phone",
            constraintChecker = object : OverrideableConstraintChecker {
                override fun check(prefs: SyncPreferences, ignoreConstraints: Boolean) =
                    evaluateSyncPreFlightConstraints(prefs, env, ignoreConstraints)
            }
        )

        crypto.generateMasterKey().use { mk ->
            val result = engine.runBackupCycle(mk, prefs, ignoreConstraints = false)
            assertTrue(result is CipherSiloResult.Failure)
            assertTrue((result as CipherSiloResult.Failure).error is CipherSiloError.NetworkError.ConstraintNotMet)
            assertTrue(storage.getHistory.isEmpty())
            assertTrue(storage.objects.isEmpty())

            // One-time override ("Sync once anyway") bypasses Wi-Fi only and proceeds.
            val overrideResult = engine.runBackupCycle(mk, prefs, ignoreConstraints = true)
            assertTrue(overrideResult is CipherSiloResult.Success)
        }
    }

    @Test
    fun noInternetBlocksEvenWhenIgnoreConstraintsIsTrue() {
        val prefs = SyncPreferences(networkConstraint = NetworkConstraint.WIFI_AND_MOBILE, requireCharging = false)
        val offlineEnv = DeviceSyncEnvironment(hasInternet = false, isMetered = false, isCharging = true)

        val errNormal = evaluateSyncPreFlightConstraints(prefs, offlineEnv, ignoreConstraints = false)
        val errOverride = evaluateSyncPreFlightConstraints(prefs, offlineEnv, ignoreConstraints = true)
        assertTrue(errNormal is CipherSiloError.NetworkError.Offline)
        assertTrue(errOverride is CipherSiloError.NetworkError.Offline)
        assertEquals(
            "No internet connection. Check Wi-Fi or mobile data and try again.",
            errNormal?.message
        )
    }

    @Test
    fun requireChargingWhenUnpluggedBlocksWithOverrideFlagAndBypassWorks() {
        val prefs = SyncPreferences(networkConstraint = NetworkConstraint.WIFI_ONLY, requireCharging = true)
        val unpluggedWifi = DeviceSyncEnvironment(hasInternet = true, isMetered = false, isCharging = false)

        val err = evaluateSyncPreFlightConstraints(prefs, unpluggedWifi, ignoreConstraints = false)
        assertTrue(err is CipherSiloError.NetworkError.ConstraintNotMet)
        val constraintErr = err as CipherSiloError.NetworkError.ConstraintNotMet
        assertTrue(constraintErr.canOverrideOnce)
        assertEquals(
            "Please plug in your device, or turn off Require charging in Backup Rules.",
            constraintErr.message
        )

        assertNull(evaluateSyncPreFlightConstraints(prefs, unpluggedWifi, ignoreConstraints = true))
        assertNull(
            evaluateSyncPreFlightConstraints(
                prefs,
                unpluggedWifi.copy(isCharging = true),
                ignoreConstraints = false
            )
        )
    }
}
