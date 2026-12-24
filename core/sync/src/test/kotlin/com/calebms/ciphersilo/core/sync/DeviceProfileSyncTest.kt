package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.crypto.CipherSiloCryptoEngine
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.ManifestRecordType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceProfileSyncTest {

    private val crypto = CipherSiloCryptoEngine(TestSodiumPrimitives())
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun legacyV100ProfileJsonWithoutPlatformOrFirstConnectedAtParsesCleanly() = runTest {
        val storage = InMemoryStorageProvider()
        val storeA = InMemoryVaultLocalStore()
        val engineA = JournalSyncEngine(storage, crypto, storeA, localDeviceId = "dev-a")

        val legacyJson = """
            {
              "deviceId": "dev-legacy",
              "friendlyName": "OnePlus CPH2719",
              "appVersion": "1.0.0",
              "lastSyncEpochMs": 1735000000000
            }
        """.trimIndent()

        crypto.generateMasterKey().use { mk ->
            val key = CryptoConstants.deviceProfileObjectKey("dev-legacy")
            val enc = (crypto.encryptManifestRecord(
                masterKey = mk,
                recordType = ManifestRecordType.DEVICE_PROFILE,
                objectKey = key,
                payloadJsonUtf8 = legacyJson,
                compressGzip = true
            ) as CipherSiloResult.Success).value
            storage.objects[key] = enc

            val pulled = engineA.pullDeviceProfiles(mk)
            assertTrue(pulled is CipherSiloResult.Success)
            val list = storeA.observeDeviceProfiles().first()
            assertEquals(1, list.size)
            assertEquals("dev-legacy", list.first().deviceId)
            assertEquals("OnePlus CPH2719", list.first().friendlyName)
            assertEquals("Android", list.first().platform)
            assertEquals(0L, list.first().firstConnectedAtEpochMs)
            assertEquals("1.0.0", list.first().appVersion)
        }
    }

    @Test
    fun pullDeviceProfilesHydratesMultipleDevicesAndPreservesFirstConnectedAt() = runTest {
        val storage = InMemoryStorageProvider()
        val storeA = InMemoryVaultLocalStore()
        val storeB = InMemoryVaultLocalStore()
        val engineA = JournalSyncEngine(storage, crypto, storeA, localDeviceId = "dev-a")
        val engineB = JournalSyncEngine(storage, crypto, storeB, localDeviceId = "dev-b")

        crypto.generateMasterKey().use { mk ->
            val firstTimeA = 1_700_000_000_000L
            val laterTimeA = 1_700_086_400_000L
            val timeB = 1_700_043_200_000L

            assertTrue(
                engineA.publishDeviceProfile(
                    mk,
                    DeviceProfile(
                        deviceId = "dev-a",
                        friendlyName = "Pixel 9",
                        appVersion = "1.0.1",
                        lastSyncEpochMs = firstTimeA,
                        platform = "Android",
                        firstConnectedAtEpochMs = firstTimeA
                    )
                ) is CipherSiloResult.Success
            )
            // Re-publish device A with firstConnectedAtEpochMs = 0 -> original timestamp preserved!
            assertTrue(
                engineA.publishDeviceProfile(
                    mk,
                    DeviceProfile(
                        deviceId = "dev-a",
                        friendlyName = "Pixel 9",
                        appVersion = "1.0.1",
                        lastSyncEpochMs = laterTimeA,
                        platform = "Android",
                        firstConnectedAtEpochMs = 0L
                    )
                ) is CipherSiloResult.Success
            )
            assertTrue(
                engineB.publishDeviceProfile(
                    mk,
                    DeviceProfile(
                        deviceId = "dev-b",
                        friendlyName = "OnePlus CPH2719",
                        appVersion = "1.0.1",
                        lastSyncEpochMs = timeB,
                        platform = "Android",
                        firstConnectedAtEpochMs = timeB
                    )
                ) is CipherSiloResult.Success
            )

            // Add a non-.enc stray marker under devices/ to verify filtering skips it safely.
            storage.objects["devices/.keep"] = byteArrayOf(1, 2, 3)

            // Device A pulls all profiles and sees BOTH devices with preserved firstConnectedAt!
            val pulled = engineA.pullDeviceProfiles(mk)
            assertTrue(pulled is CipherSiloResult.Success)
            val devices = storeA.observeDeviceProfiles().first()
            assertEquals(2, devices.size)

            val devA = devices.first { it.deviceId == "dev-a" }
            assertEquals(firstTimeA, devA.firstConnectedAtEpochMs)
            assertEquals(laterTimeA, devA.lastSyncEpochMs)

            val devB = devices.first { it.deviceId == "dev-b" }
            assertEquals("OnePlus CPH2719", devB.friendlyName)
            assertEquals(timeB, devB.firstConnectedAtEpochMs)

            // Verify legacy DTO parsing directly via Json.
            val parsed = json.decodeFromString<DeviceProfileDto>(
                """{"deviceId":"x","friendlyName":"Laptop","appVersion":"1.0.0","lastSyncEpochMs":10}"""
            )
            assertEquals("Android", parsed.platform)
            assertEquals(0L, parsed.firstConnectedAtEpochMs)
        }
    }
}
