package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.crypto.CipherSiloCryptoEngine
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.ManifestRecordType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun removeDeviceProfileDeletesRemoteObjectIgnores404AndUpdatesLocalStore() = runTest {
        val baseStorage = InMemoryStorageProvider()
        val store = InMemoryVaultLocalStore()
        var return404 = false
        val storage = object : com.calebms.ciphersilo.core.model.StorageProvider by baseStorage {
            override suspend fun deleteObject(key: String): CipherSiloResult<Unit> {
                return if (return404) {
                    CipherSiloResult.Failure(
                        CipherSiloError.NetworkError.HttpFailure(
                            statusCode = 404,
                            providerCode = "NoSuchKey",
                            message = "Not found"
                        )
                    )
                } else {
                    baseStorage.deleteObject(key)
                }
            }
        }
        val engine = JournalSyncEngine(storage, crypto, store, localDeviceId = "dev-current")

        crypto.generateMasterKey().use { mk ->
            engine.publishDeviceProfile(
                mk,
                DeviceProfile("dev-current", "Current", "1.0.1", 10L, platform = "Android", firstConnectedAtEpochMs = 10L)
            )
            engine.publishDeviceProfile(
                mk,
                DeviceProfile("dev-stale-1", "Old Phone 1", "0.1.0", 5L, platform = "Android", firstConnectedAtEpochMs = 5L)
            )
            engine.publishDeviceProfile(
                mk,
                DeviceProfile("dev-stale-2", "Old Phone 2", "0.1.0", 4L, platform = "Android", firstConnectedAtEpochMs = 4L)
            )

            // Cannot remove current device!
            val selfRes = engine.removeDeviceProfile("dev-current")
            assertTrue(selfRes is CipherSiloResult.Failure)
            assertTrue(baseStorage.objects.containsKey(CryptoConstants.deviceProfileObjectKey("dev-current")))

            // Removing stale-1 deletes remote object and updates local store immediately.
            val rem1 = engine.removeDeviceProfile("dev-stale-1")
            assertTrue(rem1 is CipherSiloResult.Success)
            assertFalse(baseStorage.objects.containsKey(CryptoConstants.deviceProfileObjectKey("dev-stale-1")))
            assertEquals(setOf("dev-current", "dev-stale-2"), store.observeDeviceProfiles().first().map { it.deviceId }.toSet())

            // Removing stale-2 when remote already returns 404 / NoSuchKey still succeeds and clears local cache.
            return404 = true
            val rem2 = engine.removeDeviceProfile("dev-stale-2")
            assertTrue(rem2 is CipherSiloResult.Success)
            assertEquals(setOf("dev-current"), store.observeDeviceProfiles().first().map { it.deviceId }.toSet())
        }
    }

    @Test
    fun pullDeviceProfilesPrunesStaleNonCurrentRemoteDevices() = runTest {
        val storage = InMemoryStorageProvider()
        val store = InMemoryVaultLocalStore()
        val engine = JournalSyncEngine(storage, crypto, store, localDeviceId = "dev-current")

        crypto.generateMasterKey().use { mk ->
            engine.publishDeviceProfile(
                mk,
                DeviceProfile("dev-current", "Current", "1.0.1", 10L, platform = "Android", firstConnectedAtEpochMs = 10L)
            )
            // Seed a stale cached device that no longer exists in the bucket.
            store.upsertDeviceProfile(
                DeviceProfile("dev-deleted-remotely", "Gone", "0.1.0", 1L)
            )
            val pulled = engine.pullDeviceProfiles(mk)
            assertTrue(pulled is CipherSiloResult.Success)
            assertEquals(listOf("dev-current"), store.observeDeviceProfiles().first().map { it.deviceId })
        }
    }
}
