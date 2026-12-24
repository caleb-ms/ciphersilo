package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.database.VaultLocalStore
import com.calebms.ciphersilo.core.model.BackupSourceType
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.LocalReconciliationSummary
import com.calebms.ciphersilo.core.model.VaultFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.codec.digest.Blake3
import java.io.InputStream

/**
 * Read-only, rule-independent local media reconciliation engine.
 *
 * Invariants:
 * - Completely independent of enabled `backup_rules` — never enables rules or enqueues uploads.
 * - Matches strictly by exact `plainSizeBytes` followed by streaming **BLAKE3-256** content hash
 *   (never matches by filename or size alone, never loads whole files into RAM).
 * - Device-local updates only (`localUri`, `localPresenceState`, `localLastCheckedAtEpochMs`);
 *   never emits journal ops and never deletes remote cloud backups.
 */
class LocalReconciliationEngine(
    private val localStore: VaultLocalStore,
    private val mediaSource: LocalMediaSource,
    private val clockEpochMs: () -> Long = System::currentTimeMillis,
    private val reconciliationSafTreeUrisProvider: () -> List<String> = { emptyList() }
) {

    suspend fun reconcile(
        onProgress: (matched: Int, totalCloudOnly: Int) -> Unit = { _, _ -> }
    ): LocalReconciliationSummary = withContext(Dispatchers.IO) {
        val now = clockEpochMs()
        val allActive = localStore.getAllFileRecordsIncludingDeleted()
            .filter { !it.file.isDeleted }

        // 1. Verify existing LOCAL_AND_BACKED_UP records; downgrade unreadable copies to CLOUD_ONLY.
        var downgraded = 0
        val cloudOnlyBySize = mutableMapOf<Long, MutableList<com.calebms.ciphersilo.core.database.StoredFileRecord>>()

        for (record in allActive) {
            val file = record.file
            if (file.localPresenceState == LocalPresenceState.LOCAL_AND_BACKED_UP) {
                val uri = file.localUri
                if (uri.isNullOrBlank() || !mediaSource.exists(uri)) {
                    val downgradedRec = record.copy(
                        file = file.copy(
                            localUri = null,
                            localPresenceState = LocalPresenceState.CLOUD_ONLY,
                            localLastCheckedAtEpochMs = now
                        )
                    )
                    localStore.upsertFileRecord(downgradedRec)
                    cloudOnlyBySize.getOrPut(file.plainSizeBytes) { mutableListOf() }.add(downgradedRec)
                    downgraded++
                }
            } else if (file.localPresenceState == LocalPresenceState.CLOUD_ONLY) {
                cloudOnlyBySize.getOrPut(file.plainSizeBytes) { mutableListOf() }.add(record)
            }
        }

        val totalCloudOnly = cloudOnlyBySize.values.sumOf { it.size }
        onProgress(0, totalCloudOnly)
        if (totalCloudOnly == 0) {
            return@withContext LocalReconciliationSummary(
                matchedCount = 0,
                downgradedCount = downgraded,
                remainingCloudOnlyCount = 0
            )
        }

        // 2. Discover candidate files matching any CLOUD_ONLY plainSizeBytes across all accessible sources.
        val targetSizes = cloudOnlyBySize.keys.toSet()
        val candidatesByUri = collectCandidatesForSizes(targetSizes)

        // 3. Stream BLAKE3-256 only for size-matched candidates and link exact hash matches.
        var matched = 0
        for (candidate in candidatesByUri.values) {
            val bucket = cloudOnlyBySize[candidate.sizeBytes] ?: continue
            if (bucket.isEmpty()) continue

            val hashHex = runCatching {
                computeStreamingBlake3Hex { mediaSource.openInputStream(candidate.localUri) }
            }.getOrNull() ?: continue

            val iterator = bucket.iterator()
            while (iterator.hasNext()) {
                val rec = iterator.next()
                if (rec.file.contentHashHex.equals(hashHex, ignoreCase = true)) {
                    localStore.upsertFileRecord(
                        rec.copy(
                            file = rec.file.copy(
                                localUri = candidate.localUri,
                                localPresenceState = LocalPresenceState.LOCAL_AND_BACKED_UP,
                                localLastCheckedAtEpochMs = now
                            )
                        )
                    )
                    iterator.remove()
                    matched++
                    onProgress(matched, totalCloudOnly)
                }
            }
        }

        LocalReconciliationSummary(
            matchedCount = matched,
            downgradedCount = downgraded,
            remainingCloudOnlyCount = (totalCloudOnly - matched).coerceAtLeast(0)
        )
    }

    /**
     * Quick pre-download check for a single `CLOUD_ONLY` file: if an exact `plainSizeBytes` +
     * BLAKE3 match already exists on this phone, links `localUri` in Room and returns it.
     */
    suspend fun findLocalMatchForSingleFile(file: VaultFile): String? = withContext(Dispatchers.IO) {
        val candidates = collectCandidatesForSizes(setOf(file.plainSizeBytes))
        for (candidate in candidates.values) {
            val hashHex = runCatching {
                computeStreamingBlake3Hex { mediaSource.openInputStream(candidate.localUri) }
            }.getOrNull() ?: continue
            if (hashHex.equals(file.contentHashHex, ignoreCase = true)) {
                val rec = localStore.getFileRecordById(file.fileId)
                if (rec != null && !rec.file.isDeleted) {
                    localStore.upsertFileRecord(
                        rec.copy(
                            file = rec.file.copy(
                                localUri = candidate.localUri,
                                localPresenceState = LocalPresenceState.LOCAL_AND_BACKED_UP,
                                localLastCheckedAtEpochMs = clockEpochMs()
                            )
                        )
                    )
                }
                return@withContext candidate.localUri
            }
        }
        null
    }

    private suspend fun collectCandidatesForSizes(
        targetSizes: Set<Long>
    ): LinkedHashMap<String, LocalMediaCandidate> {
        val candidatesByUri = linkedMapOf<String, LocalMediaCandidate>()
        for (candidate in mediaSource.scanAllAccessibleMatchingSizes(targetSizes)) {
            if (candidate.sizeBytes in targetSizes) {
                candidatesByUri.putIfAbsent(candidate.localUri, candidate)
            }
        }
        val rules = localStore.getBackupRules()
        val safTreeUris = linkedSetOf<String>()
        reconciliationSafTreeUrisProvider().forEach { uri ->
            if (uri.isNotBlank()) safTreeUris.add(uri)
        }
        rules.forEach { rule ->
            if (rule.sourceType == BackupSourceType.SAF_TREE && rule.sourceIdentifier.isNotBlank()) {
                safTreeUris.add(rule.sourceIdentifier)
            }
        }
        for (treeUri in safTreeUris) {
            val scoped = runCatching {
                mediaSource.scanSafTreeMatchingSizes(treeUri, targetSizes)
            }.getOrDefault(emptyList())
            for (candidate in scoped) {
                if (candidate.sizeBytes in targetSizes) {
                    candidatesByUri.putIfAbsent(candidate.localUri, candidate)
                }
            }
        }
        for (rule in rules) {
            if (rule.sourceType == BackupSourceType.FS_PATH) {
                val scoped = runCatching { mediaSource.scanRule(rule) }.getOrDefault(emptyList())
                for (candidate in scoped) {
                    if (candidate.sizeBytes in targetSizes) {
                        candidatesByUri.putIfAbsent(candidate.localUri, candidate)
                    }
                }
            }
        }
        return candidatesByUri
    }

    private fun computeStreamingBlake3Hex(openStream: () -> InputStream): String {
        val hasher = Blake3.initHash()
        val buf = ByteArray(256 * 1024)
        openStream().use { input ->
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                if (read == buf.size) hasher.update(buf) else hasher.update(buf, 0, read)
            }
        }
        val digest = ByteArray(32)
        hasher.doFinalize(digest)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
