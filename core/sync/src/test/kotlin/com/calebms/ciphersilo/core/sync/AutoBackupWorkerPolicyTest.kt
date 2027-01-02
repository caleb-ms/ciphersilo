package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoBackupWorkerPolicyTest {

    @Test
    fun classifiesTransientPermanentAndBenignOutcomesCorrectly() {
        assertEquals(
            AutoBackupWorkerOutcome.RETRY,
            classifyAutoBackupWorkerOutcome(CipherSiloResult.Failure(CipherSiloError.NetworkError.Timeout()))
        )
        assertEquals(
            AutoBackupWorkerOutcome.RETRY,
            classifyAutoBackupWorkerOutcome(CipherSiloResult.Failure(CipherSiloError.NetworkError.Offline()))
        )
        assertEquals(
            AutoBackupWorkerOutcome.RETRY,
            classifyAutoBackupWorkerOutcome(
                CipherSiloResult.Failure(CipherSiloError.NetworkError.HttpFailure(503, "ServiceUnavailable", "Busy"))
            )
        )
        assertEquals(
            AutoBackupWorkerOutcome.RETRY,
            classifyAutoBackupWorkerOutcome(
                CipherSiloResult.Success(
                    BackupCycleReport(0, 0, uploadedCount = 1, null, null, failedCount = 1, hasTransientFailure = true)
                )
            )
        )

        assertEquals(
            AutoBackupWorkerOutcome.FAILURE,
            classifyAutoBackupWorkerOutcome(CipherSiloResult.Failure(CipherSiloError.AuthError.AccessDenied()))
        )
        assertEquals(
            AutoBackupWorkerOutcome.FAILURE,
            classifyAutoBackupWorkerOutcome(CipherSiloResult.Failure(CipherSiloError.AuthError.InvalidCredentials()))
        )
        assertEquals(
            AutoBackupWorkerOutcome.FAILURE,
            classifyAutoBackupWorkerOutcome(CipherSiloResult.Failure(CipherSiloError.StorageError.BucketNotFound()))
        )
        assertEquals(
            AutoBackupWorkerOutcome.FAILURE,
            classifyAutoBackupWorkerOutcome(CipherSiloResult.Failure(CipherSiloError.AuthError.VaultLocked))
        )

        assertEquals(
            AutoBackupWorkerOutcome.SUCCESS,
            classifyAutoBackupWorkerOutcome(CipherSiloResult.Failure(CipherSiloError.SyncError.SyncAlreadyRunning))
        )
        assertEquals(
            AutoBackupWorkerOutcome.SUCCESS,
            classifyAutoBackupWorkerOutcome(CipherSiloResult.Failure(CipherSiloError.NetworkError.ConstraintNotMet("Wi-Fi only")))
        )
        assertEquals(
            AutoBackupWorkerOutcome.SUCCESS,
            classifyAutoBackupWorkerOutcome(
                CipherSiloResult.Success(BackupCycleReport(0, 0, uploadedCount = 2, null, null))
            )
        )
    }
}
