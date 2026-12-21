package com.calebms.ciphersilo.feature.vault

import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.FolderDeletionSummary
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import com.calebms.ciphersilo.core.model.VaultRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update

enum class VaultViewMode {
    LIST,
    GRID
}

/** Smart UX rules per Blueprint Flow C Tab 2. */
fun VaultFile.shouldShowDownloadButton(): Boolean =
    localPresenceState == LocalPresenceState.CLOUD_ONLY

fun VaultFile.shouldShowOpenLocalButton(): Boolean =
    localPresenceState == LocalPresenceState.LOCAL_AND_BACKED_UP

data class VaultUiState(
    val breadcrumbs: List<Pair<String, String>> = listOf("main-root" to "Main"),
    val viewMode: VaultViewMode = VaultViewMode.LIST,
    val selectedFileIds: Set<String> = emptySet(),
    val pendingDeletionWarning: FolderDeletionSummary? = null,
    val message: String? = null
) {
    val currentFolderId: String get() = breadcrumbs.last().first
    val currentFolderName: String get() = breadcrumbs.last().second
    val canNavigateUp: Boolean get() = breadcrumbs.size > 1
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class VaultBrowserController(
    private val repository: VaultRepository
) {
    private val _state = MutableStateFlow(VaultUiState())
    val state: StateFlow<VaultUiState> = _state.asStateFlow()

    val childFolders: Flow<List<VaultFolder>> = _state.flatMapLatest { s ->
        repository.observeFolders(s.currentFolderId)
    }

    val filesInCurrentFolder: Flow<List<VaultFile>> = _state.flatMapLatest { s ->
        repository.observeFiles(s.currentFolderId)
    }

    fun openFolder(folder: VaultFolder) {
        _state.update {
            it.copy(
                breadcrumbs = it.breadcrumbs + (folder.folderId to folder.name),
                selectedFileIds = emptySet(),
                message = null
            )
        }
    }

    fun navigateUp() {
        _state.update {
            if (it.breadcrumbs.size <= 1) it
            else it.copy(breadcrumbs = it.breadcrumbs.dropLast(1), selectedFileIds = emptySet(), message = null)
        }
    }

    fun toggleViewMode() {
        _state.update {
            it.copy(viewMode = if (it.viewMode == VaultViewMode.LIST) VaultViewMode.GRID else VaultViewMode.LIST)
        }
    }

    fun toggleSelectFile(fileId: String) {
        _state.update { s ->
            val updated = if (fileId in s.selectedFileIds) s.selectedFileIds - fileId else s.selectedFileIds + fileId
            s.copy(selectedFileIds = updated)
        }
    }

    fun clearSelection() {
        _state.update { it.copy(selectedFileIds = emptySet()) }
    }

    suspend fun createFolder(name: String) {
        val parentId = _state.value.currentFolderId
        when (val res = repository.createFolder(parentId, name)) {
            is CipherSiloResult.Success -> _state.update { it.copy(message = "Created folder \"${res.value.name}\".") }
            is CipherSiloResult.Failure -> _state.update { it.copy(message = res.error.message) }
        }
    }

    suspend fun renameFolder(folderId: String, newName: String) {
        when (val res = repository.renameFolder(folderId, newName)) {
            is CipherSiloResult.Success -> _state.update { s ->
                val updatedCrumbs = s.breadcrumbs.map { (id, label) ->
                    if (id == folderId) id to res.value.name else id to label
                }
                s.copy(breadcrumbs = updatedCrumbs, message = "Renamed to \"${res.value.name}\".")
            }
            is CipherSiloResult.Failure -> _state.update { it.copy(message = res.error.message) }
        }
    }

    suspend fun requestDeleteFolder(folderId: String) {
        when (val summary = repository.summarizeFolderDeletion(folderId)) {
            is CipherSiloResult.Success -> _state.update { it.copy(pendingDeletionWarning = summary.value, message = null) }
            is CipherSiloResult.Failure -> _state.update { it.copy(message = summary.error.message) }
        }
    }

    fun dismissDeleteWarning() {
        _state.update { it.copy(pendingDeletionWarning = null) }
    }

    suspend fun confirmDeleteFolder() {
        val warning = _state.value.pendingDeletionWarning ?: return
        when (val res = repository.deleteFolder(warning.folderId)) {
            is CipherSiloResult.Success -> _state.update { s ->
                val trimmedCrumbs = if (s.currentFolderId == warning.folderId && s.breadcrumbs.size > 1) {
                    s.breadcrumbs.dropLast(1)
                } else s.breadcrumbs
                s.copy(
                    breadcrumbs = trimmedCrumbs,
                    pendingDeletionWarning = null,
                    message = "Deleted \"${warning.folderName}\" (${warning.fileCount} item(s))."
                )
            }
            is CipherSiloResult.Failure -> _state.update {
                it.copy(pendingDeletionWarning = null, message = res.error.message)
            }
        }
    }

    suspend fun moveSelectedFiles(targetFolderId: String) {
        val ids = _state.value.selectedFileIds.toList()
        if (ids.isEmpty()) return
        when (val res = repository.moveFiles(ids, targetFolderId)) {
            is CipherSiloResult.Success -> _state.update { it.copy(selectedFileIds = emptySet(), message = "Moved ${ids.size} file(s).") }
            is CipherSiloResult.Failure -> _state.update { it.copy(message = res.error.message) }
        }
    }

    suspend fun deleteSelectedFiles() {
        val ids = _state.value.selectedFileIds.toList()
        if (ids.isEmpty()) return
        when (val res = repository.deleteFiles(ids)) {
            is CipherSiloResult.Success -> _state.update { it.copy(selectedFileIds = emptySet(), message = "Deleted ${ids.size} file(s) from vault.") }
            is CipherSiloResult.Failure -> _state.update { it.copy(message = res.error.message) }
        }
    }

    suspend fun downloadFile(fileId: String) {
        when (val res = repository.enqueueDownloads(listOf(fileId))) {
            is CipherSiloResult.Success -> _state.update { it.copy(message = "Queued download.") }
            is CipherSiloResult.Failure -> _state.update { it.copy(message = res.error.message) }
        }
    }

    suspend fun downloadSelectedFiles() {
        val ids = _state.value.selectedFileIds.toList()
        if (ids.isEmpty()) return
        when (val res = repository.enqueueDownloads(ids)) {
            is CipherSiloResult.Success -> _state.update { it.copy(selectedFileIds = emptySet(), message = "Queued ${res.value.size} download(s).") }
            is CipherSiloResult.Failure -> _state.update { it.copy(message = res.error.message) }
        }
    }

    fun dismissMessage() {
        _state.update { it.copy(message = null) }
    }
}
