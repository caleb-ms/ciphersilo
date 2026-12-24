package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.database.DeviceSyncWatermark
import com.calebms.ciphersilo.core.database.PendingJournalOutboxOp
import com.calebms.ciphersilo.core.database.StoredFileRecord
import com.calebms.ciphersilo.core.database.VaultLocalStore
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.CryptoEngine
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.ManifestRecordType
import com.calebms.ciphersilo.core.model.MasterKey
import com.calebms.ciphersilo.core.model.StorageProvider
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.util.UUID

data class PullSummary(
    val snapshotApplied: String?,
    val journalsApplied: Int,
    val uncompactedJournalCount: Int
)

data class SyncCycleResult(
    val pullSummary: PullSummary,
    val flushedJournalSeq: Long?,
    val createdSnapshotKey: String?
)

/**
 * Lock-free multi-device metadata sync engine (Backblaze B2 safe — zero conditional writes).
 *
 * Writes strictly under `manifests/journals/<localDeviceId>/<zeroPaddedSeq>.enc`, batching all
 * mutations from a sync cycle into ONE journal object (Hard Guardrail #6).
 */
class JournalSyncEngine(
    private val storage: StorageProvider,
    private val crypto: CryptoEngine,
    private val localStore: VaultLocalStore,
    private val localDeviceId: String,
    private val compactionThreshold: Int = DEFAULT_COMPACTION_THRESHOLD,
    private val clockEpochMs: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** Records a local folder creation/rename/deletion locally and queues it for the next batched flush. */
    suspend fun recordLocalFolderMutation(folder: VaultFolder) {
        val stamped = folder.copy(
            modifiedByDeviceId = localDeviceId,
            updatedAtEpochMs = maxOf(folder.updatedAtEpochMs, clockEpochMs())
        )
        val merged = LwwMergePolicy.mergeFolder(localStore.getFolderById(stamped.folderId), stamped)
        localStore.upsertFolder(merged)
        localStore.enqueuePendingJournalOp(
            PendingJournalOutboxOp(
                opId = UUID.randomUUID().toString(),
                entityType = ENTITY_FOLDER,
                entityId = merged.folderId,
                payloadJson = json.encodeToString<JournalOpDto>(merged.toJournalOp()),
                createdAtEpochMs = merged.updatedAtEpochMs
            )
        )
    }

    /** Records a local file addition/move/deletion locally and queues it for the next batched flush. */
    suspend fun recordLocalFileMutation(file: VaultFile) {
        val stamped = StoredFileRecord(
            file = file.copy(updatedAtEpochMs = maxOf(file.updatedAtEpochMs, clockEpochMs())),
            modifiedByDeviceId = localDeviceId
        )
        val merged = LwwMergePolicy.mergeFile(localStore.getFileRecordById(file.fileId), stamped)
        localStore.upsertFileRecord(merged)
        localStore.enqueuePendingJournalOp(
            PendingJournalOutboxOp(
                opId = UUID.randomUUID().toString(),
                entityType = ENTITY_FILE,
                entityId = merged.file.fileId,
                payloadJson = json.encodeToString<JournalOpDto>(merged.toJournalOp()),
                createdAtEpochMs = merged.file.updatedAtEpochMs
            )
        )
    }

    /**
     * Pulls the newest snapshot (if newer than local) and replays all unseen remote journals
     * in deterministic `(seq, deviceId)` order using [LwwMergePolicy].
     */
    suspend fun pullRemoteChanges(masterKey: MasterKey): CipherSiloResult<PullSummary> = withContext(ioDispatcher) {
        val now = clockEpochMs()
        val existingWatermarks = localStore.getAllWatermarks().associateBy { it.deviceId }.toMutableMap()
        val knownSnapshotId = existingWatermarks.values.mapNotNull { it.lastSnapshotId }.maxOrNull()
        var appliedSnapshotId: String? = null

        // 1. Discover newest snapshot.
        val snapshotKeys = when (val list = listAllKeys(CryptoConstants.SNAPSHOTS_PREFIX)) {
            is CipherSiloResult.Success -> list.value
            is CipherSiloResult.Failure -> return@withContext list
        }
        val newestSnapshotKey = snapshotKeys.maxByOrNull { parseSnapshotSortKey(it) }
        if (newestSnapshotKey != null) {
            val snapshotId = newestSnapshotKey.removePrefix(CryptoConstants.SNAPSHOTS_PREFIX).removeSuffix(".enc")
            val shouldApply = knownSnapshotId == null || parseSnapshotId(snapshotId) > parseSnapshotId(knownSnapshotId)
            if (shouldApply) {
                val snapDto = when (val loaded = downloadAndDecrypt<VaultSnapshotDto>(
                    masterKey = masterKey,
                    recordType = ManifestRecordType.SNAPSHOT,
                    objectKey = newestSnapshotKey
                )) {
                    is CipherSiloResult.Success -> loaded.value
                    is CipherSiloResult.Failure -> return@withContext loaded
                }

                for (folderOp in snapDto.folders) {
                    val incoming = folderOp.toDomain()
                    val merged = LwwMergePolicy.mergeFolder(localStore.getFolderById(incoming.folderId), incoming)
                    localStore.upsertFolder(merged)
                }
                for (fileOp in snapDto.files) {
                    val incoming = fileOp.toStoredRecord()
                    val merged = LwwMergePolicy.mergeFile(localStore.getFileRecordById(incoming.file.fileId), incoming)
                    localStore.upsertFileRecord(merged)
                }
                for ((deviceId, seq) in snapDto.watermarks) {
                    val prev = existingWatermarks[deviceId]
                    val mergedWm = DeviceSyncWatermark(
                        deviceId = deviceId,
                        lastAppliedSeq = maxOf(prev?.lastAppliedSeq ?: 0L, seq),
                        lastSnapshotId = snapshotId,
                        lastSyncedAtEpochMs = now
                    )
                    existingWatermarks[deviceId] = mergedWm
                    localStore.upsertWatermark(mergedWm)
                }
                // Always record snapshotId on localDeviceId watermark even if snapshot had no ops from us.
                val selfWm = existingWatermarks[localDeviceId]
                val updatedSelf = DeviceSyncWatermark(
                    deviceId = localDeviceId,
                    lastAppliedSeq = selfWm?.lastAppliedSeq ?: 0L,
                    lastSnapshotId = snapshotId,
                    lastSyncedAtEpochMs = now
                )
                existingWatermarks[localDeviceId] = updatedSelf
                localStore.upsertWatermark(updatedSelf)
                appliedSnapshotId = snapshotId
            }
        }

        // 2. Discover & replay unseen journals deterministically.
        val journalKeys = when (val list = listAllKeys(CryptoConstants.JOURNALS_PREFIX)) {
            is CipherSiloResult.Success -> list.value
            is CipherSiloResult.Failure -> return@withContext list
        }
        val parsedEntries = journalKeys.mapNotNull { parseJournalEntry(it) }
            .sortedWith(compareBy<JournalKeyEntry>({ it.seq }, { it.deviceId }))

        val effectiveSnapshotId = appliedSnapshotId ?: knownSnapshotId
        val unseen = parsedEntries.filter { entry ->
            val currentSeq = existingWatermarks[entry.deviceId]?.lastAppliedSeq ?: 0L
            entry.seq > currentSeq
        }

        var journalsApplied = 0
        for (entry in unseen) {
            val batch = when (val loaded = downloadAndDecrypt<JournalBatchDto>(
                masterKey = masterKey,
                recordType = ManifestRecordType.JOURNAL,
                objectKey = entry.key
            )) {
                is CipherSiloResult.Success -> loaded.value
                is CipherSiloResult.Failure -> return@withContext loaded
            }

            applyJournalOps(batch.ops)

            val prev = existingWatermarks[entry.deviceId]
            val updated = DeviceSyncWatermark(
                deviceId = entry.deviceId,
                lastAppliedSeq = maxOf(prev?.lastAppliedSeq ?: 0L, entry.seq),
                lastSnapshotId = effectiveSnapshotId ?: prev?.lastSnapshotId,
                lastSyncedAtEpochMs = now
            )
            existingWatermarks[entry.deviceId] = updated
            localStore.upsertWatermark(updated)
            journalsApplied++
        }

        val uncompactedCount = if (newestSnapshotKey == null) {
            parsedEntries.size
        } else {
            countEntriesAfterLastSnapshot(
                entries = parsedEntries,
                watermarks = existingWatermarks,
                justApplied = journalsApplied,
                snapshotJustApplied = appliedSnapshotId != null
            )
        }

        CipherSiloResult.Success(
            PullSummary(
                snapshotApplied = appliedSnapshotId,
                journalsApplied = journalsApplied,
                uncompactedJournalCount = uncompactedCount
            )
        )
    }

    /**
     * Flushes all queued local mutations into ONE encrypted journal object (never one per file).
     */
    suspend fun flushPendingJournal(masterKey: MasterKey): CipherSiloResult<Long?> = withContext(ioDispatcher) {
        val pending = localStore.getPendingJournalOps()
        if (pending.isEmpty()) return@withContext CipherSiloResult.Success(null)

        val ops = pending.map { json.decodeFromString<JournalOpDto>(it.payloadJson) }
        val prevWatermark = localStore.getWatermark(localDeviceId)
        val nextSeq = (prevWatermark?.lastAppliedSeq ?: 0L) + 1L
        val now = clockEpochMs()
        val key = CryptoConstants.journalObjectKey(localDeviceId, nextSeq)

        val batch = JournalBatchDto(
            version = 1,
            deviceId = localDeviceId,
            seq = nextSeq,
            createdAtEpochMs = now,
            ops = ops
        )
        val encrypted = when (val enc = crypto.encryptManifestRecord(
            masterKey = masterKey,
            recordType = ManifestRecordType.JOURNAL,
            objectKey = key,
            payloadJsonUtf8 = json.encodeToString(batch),
            compressGzip = true
        )) {
            is CipherSiloResult.Success -> enc.value
            is CipherSiloResult.Failure -> return@withContext enc
        }

        when (val put = storage.putObject(key, encrypted.size.toLong()) { ByteArrayInputStream(encrypted) }) {
            is CipherSiloResult.Success -> Unit
            is CipherSiloResult.Failure -> return@withContext put
        }

        localStore.removePendingJournalOps(pending.map { it.opId })
        localStore.upsertWatermark(
            DeviceSyncWatermark(
                deviceId = localDeviceId,
                lastAppliedSeq = nextSeq,
                lastSnapshotId = prevWatermark?.lastSnapshotId,
                lastSyncedAtEpochMs = now
            )
        )
        CipherSiloResult.Success(nextSeq)
    }

    /** Writes a compacted encrypted snapshot if uncompacted journal count reaches [compactionThreshold]. */
    suspend fun compactIfNeeded(
        masterKey: MasterKey,
        uncompactedJournalCount: Int
    ): CipherSiloResult<String?> {
        if (uncompactedJournalCount < compactionThreshold) {
            return CipherSiloResult.Success(null)
        }
        return writeSnapshot(masterKey)
    }

    /** Forces writing a compacted encrypted snapshot containing all folders, files, tombstones, and watermarks. */
    suspend fun writeSnapshot(masterKey: MasterKey): CipherSiloResult<String> = withContext(ioDispatcher) {
        val now = clockEpochMs()
        val snapshotKey = CryptoConstants.snapshotObjectKey(now, localDeviceId)
        val snapshotId = snapshotKey.removePrefix(CryptoConstants.SNAPSHOTS_PREFIX).removeSuffix(".enc")

        val allFolders = localStore.getAllFoldersIncludingDeleted().map { it.toJournalOp() }
        val allFiles = localStore.getAllFileRecordsIncludingDeleted().map { it.toJournalOp() }
        val allWatermarks = localStore.getAllWatermarks().associate { it.deviceId to it.lastAppliedSeq }

        val snapshotDto = VaultSnapshotDto(
            version = 1,
            snapshotId = snapshotId,
            createdAtEpochMs = now,
            createdByDeviceId = localDeviceId,
            watermarks = allWatermarks,
            folders = allFolders,
            files = allFiles
        )
        val encrypted = when (val enc = crypto.encryptManifestRecord(
            masterKey = masterKey,
            recordType = ManifestRecordType.SNAPSHOT,
            objectKey = snapshotKey,
            payloadJsonUtf8 = json.encodeToString(snapshotDto),
            compressGzip = true
        )) {
            is CipherSiloResult.Success -> enc.value
            is CipherSiloResult.Failure -> return@withContext enc
        }

        when (val put = storage.putObject(snapshotKey, encrypted.size.toLong()) { ByteArrayInputStream(encrypted) }) {
            is CipherSiloResult.Success -> Unit
            is CipherSiloResult.Failure -> return@withContext put
        }

        val selfWm = localStore.getWatermark(localDeviceId)
        localStore.upsertWatermark(
            DeviceSyncWatermark(
                deviceId = localDeviceId,
                lastAppliedSeq = selfWm?.lastAppliedSeq ?: 0L,
                lastSnapshotId = snapshotId,
                lastSyncedAtEpochMs = now
            )
        )
        CipherSiloResult.Success(snapshotKey)
    }

    /** Full sync cycle: Pull first -> Flush batched local journal -> Compact if threshold reached. */
    suspend fun syncCycle(masterKey: MasterKey): CipherSiloResult<SyncCycleResult> {
        val pull = when (val p = pullRemoteChanges(masterKey)) {
            is CipherSiloResult.Success -> p.value
            is CipherSiloResult.Failure -> return p
        }
        val flushedSeq = when (val f = flushPendingJournal(masterKey)) {
            is CipherSiloResult.Success -> f.value
            is CipherSiloResult.Failure -> return f
        }
        val totalUncompacted = pull.uncompactedJournalCount + if (flushedSeq != null) 1 else 0
        val createdSnapshot = when (val c = compactIfNeeded(masterKey, totalUncompacted)) {
            is CipherSiloResult.Success -> c.value
            is CipherSiloResult.Failure -> return c
        }
        return CipherSiloResult.Success(
            SyncCycleResult(
                pullSummary = pull,
                flushedJournalSeq = flushedSeq,
                createdSnapshotKey = createdSnapshot
            )
        )
    }

    /** Disaster recovery: clears local index caches and hydrates completely from remote snapshots + journals. */
    suspend fun rebuildLocalIndexFromBucket(masterKey: MasterKey): CipherSiloResult<PullSummary> = withContext(ioDispatcher) {
        localStore.clearIndexForRebuild()
        pullRemoteChanges(masterKey)
    }

    suspend fun publishDeviceProfile(
        masterKey: MasterKey,
        profile: DeviceProfile
    ): CipherSiloResult<Unit> = withContext(ioDispatcher) {
        val preservedFirstConnected = profile.firstConnectedAtEpochMs.takeIf { it > 0L }
            ?: localStore.getDeviceProfile(profile.deviceId)?.firstConnectedAtEpochMs?.takeIf { it > 0L }
            ?: profile.lastSyncEpochMs
        val enrichedProfile = profile.copy(
            platform = profile.platform.ifBlank { "Android" },
            firstConnectedAtEpochMs = preservedFirstConnected
        )
        val key = CryptoConstants.deviceProfileObjectKey(enrichedProfile.deviceId)
        val encrypted = when (val enc = crypto.encryptManifestRecord(
            masterKey = masterKey,
            recordType = ManifestRecordType.DEVICE_PROFILE,
            objectKey = key,
            payloadJsonUtf8 = json.encodeToString(enrichedProfile.toDto()),
            compressGzip = true
        )) {
            is CipherSiloResult.Success -> enc.value
            is CipherSiloResult.Failure -> return@withContext enc
        }
        when (val put = storage.putObject(key, encrypted.size.toLong()) { ByteArrayInputStream(encrypted) }) {
            is CipherSiloResult.Success -> {
                localStore.upsertDeviceProfile(enrichedProfile)
                CipherSiloResult.Success(Unit)
            }
            is CipherSiloResult.Failure -> put
        }
    }

    suspend fun pullDeviceProfiles(masterKey: MasterKey): CipherSiloResult<List<DeviceProfile>> = withContext(ioDispatcher) {
        val keys = when (val list = listAllKeys(CryptoConstants.DEVICES_PREFIX)) {
            is CipherSiloResult.Success -> list.value.filter { it.endsWith(".enc") }
            is CipherSiloResult.Failure -> return@withContext list
        }
        val profiles = mutableListOf<DeviceProfile>()
        val pulledIds = mutableSetOf<String>()
        for (key in keys) {
            val loaded = downloadAndDecrypt<DeviceProfileDto>(
                masterKey = masterKey,
                recordType = ManifestRecordType.DEVICE_PROFILE,
                objectKey = key
            )
            val dto = when (loaded) {
                is CipherSiloResult.Success -> loaded.value
                is CipherSiloResult.Failure -> {
                    val err = loaded.error
                    if (err is CipherSiloError.NetworkError || err is CipherSiloError.AuthError) {
                        return@withContext loaded
                    }
                    // Skip a single malformed/unrecognized entry under devices/ so valid devices still load.
                    continue
                }
            }
            val existing = localStore.getDeviceProfile(dto.deviceId)
            val preservedFirstConnected = dto.firstConnectedAtEpochMs.takeIf { it > 0L }
                ?: existing?.firstConnectedAtEpochMs?.takeIf { it > 0L }
                ?: 0L
            val domain = dto.toDomain().copy(
                platform = dto.platform.ifBlank { "Android" },
                firstConnectedAtEpochMs = preservedFirstConnected
            )
            localStore.upsertDeviceProfile(domain)
            pulledIds.add(domain.deviceId)
            profiles.add(domain)
        }
        // Prune stale local non-current device rows removed from the bucket by another device.
        val existingDevices = localStore.observeDeviceProfiles().first()
        for (cached in existingDevices) {
            if (cached.deviceId != localDeviceId && cached.deviceId !in pulledIds) {
                localStore.deleteDeviceProfile(cached.deviceId)
            }
        }
        CipherSiloResult.Success(profiles)
    }

    suspend fun removeDeviceProfile(deviceId: String): CipherSiloResult<Unit> = withContext(ioDispatcher) {
        if (deviceId == localDeviceId) {
            return@withContext CipherSiloResult.Failure(
                CipherSiloError.SyncError.SourceUnavailable("Cannot remove this device from the list.")
            )
        }
        val key = CryptoConstants.deviceProfileObjectKey(deviceId)
        val deleteResult = storage.deleteObject(key)
        val succeeded = when (deleteResult) {
            is CipherSiloResult.Success -> true
            is CipherSiloResult.Failure -> {
                val err = deleteResult.error
                err is CipherSiloError.StorageError.ObjectNotFound ||
                    (err is CipherSiloError.NetworkError.HttpFailure &&
                        (err.statusCode == 404 || err.providerCode.equals("NoSuchKey", ignoreCase = true)))
            }
        }
        if (!succeeded) {
            return@withContext deleteResult
        }
        localStore.deleteDeviceProfile(deviceId)
        CipherSiloResult.Success(Unit)
    }

    private suspend fun applyJournalOps(ops: List<JournalOpDto>) {
        for (op in ops) {
            when (op) {
                is JournalOpDto.UpsertFolder -> {
                    val incoming = op.toDomain()
                    val merged = LwwMergePolicy.mergeFolder(localStore.getFolderById(incoming.folderId), incoming)
                    localStore.upsertFolder(merged)
                }
                is JournalOpDto.UpsertFile -> {
                    val incoming = op.toStoredRecord()
                    val merged = LwwMergePolicy.mergeFile(localStore.getFileRecordById(incoming.file.fileId), incoming)
                    localStore.upsertFileRecord(merged)
                }
            }
        }
    }

    private suspend inline fun <reified T> downloadAndDecrypt(
        masterKey: MasterKey,
        recordType: ManifestRecordType,
        objectKey: String
    ): CipherSiloResult<T> = withContext(ioDispatcher) {
        val raw = when (val get = storage.getObject(objectKey)) {
            is CipherSiloResult.Success -> get.value.use { it.readBytes() }
            is CipherSiloResult.Failure -> return@withContext get
        }
        val decryptedJson = when (val dec = crypto.decryptManifestRecord(masterKey, recordType, objectKey, raw)) {
            is CipherSiloResult.Success -> dec.value
            is CipherSiloResult.Failure -> return@withContext dec
        }
        try {
            CipherSiloResult.Success(json.decodeFromString<T>(decryptedJson))
        } catch (t: Throwable) {
            CipherSiloResult.Failure(
                CipherSiloError.SyncError.JournalReplayFailed("Failed to decode $recordType JSON", t)
            )
        }
    }

    private suspend fun listAllKeys(prefix: String): CipherSiloResult<List<String>> {
        val all = mutableListOf<String>()
        var token: String? = null
        do {
            when (val page = storage.listObjects(prefix = prefix, maxKeys = 1000, continuationToken = token)) {
                is CipherSiloResult.Success -> {
                    all.addAll(page.value.objects.map { it.key })
                    token = if (page.value.isTruncated) page.value.nextContinuationToken else null
                }
                is CipherSiloResult.Failure -> return page
            }
        } while (token != null)
        return CipherSiloResult.Success(all)
    }

    private fun parseJournalEntry(key: String): JournalKeyEntry? {
        val rel = key.removePrefix(CryptoConstants.JOURNALS_PREFIX)
        val parts = rel.split('/')
        if (parts.size != 2 || !parts[1].endsWith(".enc")) return null
        val deviceId = parts[0]
        val seq = parts[1].removeSuffix(".enc").toLongOrNull() ?: return null
        return JournalKeyEntry(key = key, deviceId = deviceId, seq = seq)
    }

    private fun parseSnapshotSortKey(key: String): SnapshotIdOrder {
        val id = key.removePrefix(CryptoConstants.SNAPSHOTS_PREFIX).removeSuffix(".enc")
        return parseSnapshotId(id)
    }

    private fun parseSnapshotId(id: String): SnapshotIdOrder {
        val dash = id.indexOf('-')
        if (dash <= 0) return SnapshotIdOrder(0L, id)
        val ts = id.substring(0, dash).toLongOrNull() ?: 0L
        val dev = id.substring(dash + 1)
        return SnapshotIdOrder(ts, dev)
    }

    private fun countEntriesAfterLastSnapshot(
        entries: List<JournalKeyEntry>,
        watermarks: Map<String, DeviceSyncWatermark>,
        justApplied: Int,
        snapshotJustApplied: Boolean
    ): Int = if (snapshotJustApplied) justApplied else maxOf(justApplied, entries.count { it.seq > (watermarks[it.deviceId]?.lastAppliedSeq ?: 0L) })

    private data class JournalKeyEntry(val key: String, val deviceId: String, val seq: Long)

    private data class SnapshotIdOrder(val timestampEpochMs: Long, val deviceId: String) : Comparable<SnapshotIdOrder> {
        override fun compareTo(other: SnapshotIdOrder): Int {
            val tsCmp = timestampEpochMs.compareTo(other.timestampEpochMs)
            return if (tsCmp != 0) tsCmp else deviceId.compareTo(other.deviceId)
        }
    }

    companion object {
        const val DEFAULT_COMPACTION_THRESHOLD = 50
        private const val ENTITY_FOLDER = "folder"
        private const val ENTITY_FILE = "file"
    }
}
