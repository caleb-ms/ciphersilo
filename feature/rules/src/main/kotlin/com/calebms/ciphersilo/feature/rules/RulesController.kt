package com.calebms.ciphersilo.feature.rules

import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BackupSourceType
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.SyncPreferences
import com.calebms.ciphersilo.core.model.VaultFolder
import com.calebms.ciphersilo.core.model.VaultRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

interface SyncPreferencesGateway {
    fun observePreferences(): Flow<SyncPreferences>
    suspend fun updatePreferences(prefs: SyncPreferences)
}

class RulesController(
    private val repository: VaultRepository,
    private val prefsGateway: SyncPreferencesGateway,
    val allowAllFilesAccess: Boolean,
    private val clockEpochMs: () -> Long = System::currentTimeMillis
) {
    val rules: Flow<List<BackupRule>> = repository.observeBackupRules()
    val folders: Flow<List<VaultFolder>> = repository.observeAllFolders()
    val syncPreferences: Flow<SyncPreferences> = prefsGateway.observePreferences()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    suspend fun toggleRuleEnabled(rule: BackupRule, enabled: Boolean) {
        val resetCursor = enabled && !rule.enabled
        repository.upsertBackupRule(
            rule.copy(
                enabled = enabled,
                lastScanCursor = if (resetCursor) null else rule.lastScanCursor
            )
        )
    }

    suspend fun toggleIncludeVideos(rule: BackupRule, includeVideos: Boolean) {
        val resetCursor = includeVideos && !rule.includeVideos
        repository.upsertBackupRule(
            rule.copy(
                includeVideos = includeVideos,
                lastScanCursor = if (resetCursor) null else rule.lastScanCursor
            )
        )
    }

    suspend fun remapTargetFolder(rule: BackupRule, targetFolderId: String, targetFolderName: String? = null) {
        when (val res = repository.upsertBackupRule(rule.copy(targetFolderId = targetFolderId))) {
            is CipherSiloResult.Success -> if (!targetFolderName.isNullOrBlank()) {
                _message.value = "${rule.sourceLabel} now backs up to $targetFolderName."
            }
            is CipherSiloResult.Failure -> _message.value = res.error.message
        }
    }

    suspend fun createFolder(parentId: String, name: String): CipherSiloResult<VaultFolder> =
        repository.createFolder(parentId, name)

    suspend fun addCustomRule(
        sourceType: BackupSourceType,
        sourceIdentifier: String,
        sourceLabel: String,
        targetFolderId: String,
        includeVideos: Boolean = true
    ): CipherSiloResult<BackupRule> {
        if (sourceType == BackupSourceType.FS_PATH && !allowAllFilesAccess) {
            val msg = "Direct filesystem paths require the FOSS flavor; use a SAF folder on Google Play builds."
            _message.value = msg
            return CipherSiloResult.Failure(CipherSiloError.SyncError.SourceUnavailable(msg))
        }
        val rule = BackupRule(
            ruleId = UUID.randomUUID().toString(),
            sourceType = sourceType,
            sourceIdentifier = sourceIdentifier.trim(),
            sourceLabel = sourceLabel.trim().ifEmpty { sourceIdentifier.trim() },
            targetFolderId = targetFolderId,
            enabled = true,
            includeVideos = includeVideos,
            createdAtEpochMs = clockEpochMs()
        )
        return when (val res = repository.upsertBackupRule(rule)) {
            is CipherSiloResult.Success -> CipherSiloResult.Success(rule)
            is CipherSiloResult.Failure -> {
                _message.value = res.error.message
                res
            }
        }
    }

    suspend fun deleteRule(ruleId: String) {
        repository.deleteBackupRule(ruleId)
    }

    suspend fun updateSyncPreferences(prefs: SyncPreferences) {
        prefsGateway.updatePreferences(prefs)
    }

    fun dismissMessage() {
        _message.value = null
    }
}
