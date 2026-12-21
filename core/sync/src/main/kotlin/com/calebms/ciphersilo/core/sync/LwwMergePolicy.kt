package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.database.StoredFileRecord
import com.calebms.ciphersilo.core.model.VaultFolder

/**
 * Deterministic, lock-free Last-Write-Wins (LWW) merge policy with permanent delete tombstones.
 *
 * Properties:
 * - Commutative, associative, and idempotent across any replay order.
 * - Tie-breaker: `(updatedAtEpochMs, modifiedByDeviceId)` lexicographically.
 * - Tombstones persist permanently so deleted files/folders NEVER resurrect.
 * - The `Main` root folder (`isMainRoot = true`) can never be tombstoned.
 * - Device-local fields (`localUri`, `localPresenceState`, `localLastCheckedAtEpochMs`) are
 *   always preserved when remote metadata updates a file record.
 */
object LwwMergePolicy {

    fun mergeFolder(existing: VaultFolder?, incoming: VaultFolder): VaultFolder {
        val safeIncoming = if (incoming.isMainRoot && incoming.isDeleted) {
            incoming.copy(isDeleted = false)
        } else {
            incoming
        }
        if (existing == null) return safeIncoming

        val isMainRoot = existing.isMainRoot || safeIncoming.isMainRoot
        val existingWinsTombstone = existing.isDeleted && !safeIncoming.isDeleted && !isMainRoot
        val incomingWinsTombstone = !existing.isDeleted && safeIncoming.isDeleted && !isMainRoot

        val winner = when {
            existingWinsTombstone -> existing
            incomingWinsTombstone -> safeIncoming
            compareClock(
                safeIncoming.updatedAtEpochMs,
                safeIncoming.modifiedByDeviceId,
                existing.updatedAtEpochMs,
                existing.modifiedByDeviceId
            ) > 0 -> safeIncoming
            else -> existing
        }

        return if (isMainRoot) winner.copy(isMainRoot = true, isDeleted = false) else winner
    }

    fun mergeFile(existing: StoredFileRecord?, incoming: StoredFileRecord): StoredFileRecord {
        if (existing == null) return incoming

        val existingDeleted = existing.file.isDeleted
        val incomingDeleted = incoming.file.isDeleted

        val winner = when {
            existingDeleted && !incomingDeleted -> existing
            !existingDeleted && incomingDeleted -> incoming
            compareClock(
                incoming.file.updatedAtEpochMs,
                incoming.modifiedByDeviceId,
                existing.file.updatedAtEpochMs,
                existing.modifiedByDeviceId
            ) > 0 -> incoming
            else -> existing
        }

        // Preserve this device's local media state regardless of which remote edit won.
        return winner.copy(
            file = winner.file.copy(
                localUri = existing.file.localUri,
                localPresenceState = existing.file.localPresenceState,
                localLastCheckedAtEpochMs = existing.file.localLastCheckedAtEpochMs
            )
        )
    }

    private fun compareClock(
        timeA: Long,
        deviceA: String,
        timeB: Long,
        deviceB: String
    ): Int {
        val timeCmp = timeA.compareTo(timeB)
        return if (timeCmp != 0) timeCmp else deviceA.compareTo(deviceB)
    }
}
