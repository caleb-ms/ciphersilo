package com.calebms.ciphersilo.feature.vault

import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.FolderDeletionSummary
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.MoveUndoToken
import com.calebms.ciphersilo.core.model.TransferDirection
import com.calebms.ciphersilo.core.model.TransferStatus
import com.calebms.ciphersilo.core.model.TransferTask
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import com.calebms.ciphersilo.core.model.VaultRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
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

fun VaultFile.presenceLabel(): String = when (localPresenceState) {
    LocalPresenceState.LOCAL_AND_BACKED_UP -> "Saved locally & on cloud"
    LocalPresenceState.CLOUD_ONLY -> "Cloud only"
    LocalPresenceState.PENDING_UPLOAD -> "Uploading / Pending"
    LocalPresenceState.CONFLICT -> "Conflict"
}

data class MoveUndoEvent(
    val token: MoveUndoToken,
    val message: String
)

data class VaultSearchResults(
    val folders: List<VaultFolder>,
    val files: List<VaultFile>
)

/**
 * Pure local case-insensitive substring search over Room-cached folders and files,
 * composed with the active [VaultMediaFilter] (zero network / S3 operations).
 */
fun filterGlobalVaultSearch(
    allFiles: List<VaultFile>,
    allFolders: List<VaultFolder>,
    query: String,
    activeFilter: VaultMediaFilter
): VaultSearchResults {
    val needle = query.trim()
    if (needle.isEmpty()) return VaultSearchResults(emptyList(), emptyList())
    val matchingFolders = allFolders.filter { folder ->
        !folder.isDeleted && folder.name.contains(needle, ignoreCase = true)
    }
    val matchingFiles = allFiles.filter { file ->
        !file.isDeleted &&
            file.displayName.contains(needle, ignoreCase = true) &&
            activeFilter.matches(file)
    }
    return VaultSearchResults(folders = matchingFolders, files = matchingFiles)
}

data class VaultUiState(
    val breadcrumbs: List<Pair<String, String>> = listOf("main-root" to "Main"),
    val viewMode: VaultViewMode = VaultViewMode.LIST,
    val activeFilter: VaultMediaFilter = VaultMediaFilter.ALL,
    val isSearchActive: Boolean = false,
    val searchQuery: String = "",
    val selectedFileIds: Set<String> = emptySet(),
    val pendingDeletionWarning: FolderDeletionSummary? = null,
    val pendingUndoEvent: MoveUndoEvent? = null,
    val isRefreshing: Boolean = false,
    val message: String? = null
) {
    val currentFolderId: String get() = breadcrumbs.last().first
    val currentFolderName: String get() = breadcrumbs.last().second
    val canNavigateUp: Boolean get() = breadcrumbs.size > 1
    val isSelectionMode: Boolean get() = selectedFileIds.isNotEmpty()
    val isShowingSearchResults: Boolean get() = isSearchActive && searchQuery.isNotBlank()
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class VaultBrowserController(
    private val repository: VaultRepository
) {
    private val _state = MutableStateFlow(VaultUiState())
    val state: StateFlow<VaultUiState> = _state.asStateFlow()

    private val _reconcileProgress = MutableStateFlow<String?>(null)
    val reconcileProgress: StateFlow<String?> = _reconcileProgress.asStateFlow()

    val childFolders: Flow<List<VaultFolder>> = _state.flatMapLatest { s ->
        repository.observeFolders(s.currentFolderId)
    }

    val allFolders: Flow<List<VaultFolder>> = repository.observeAllFolders()

    val allFiles: Flow<List<VaultFile>> = repository.observeAllFiles()

    val filesInCurrentFolder: Flow<List<VaultFile>> = _state.flatMapLatest { s ->
        repository.observeFiles(s.currentFolderId)
    }

    val filteredFilesInCurrentFolder: Flow<List<VaultFile>> = combine(
        filesInCurrentFolder,
        _state
    ) { files, s ->
        files.filter { s.activeFilter.matches(it) }
    }

    val pendingUploadsInCurrentFolder: Flow<List<TransferTask>> = combine(
        _state,
        repository.observeTransferQueue()
    ) { s, queue ->
        queue.filter { task ->
            task.direction == TransferDirection.UPLOAD &&
                task.targetFolderId == s.currentFolderId &&
                (task.status == TransferStatus.QUEUED ||
                    task.status == TransferStatus.RUNNING ||
                    task.status == TransferStatus.PAUSED)
        }
    }

    suspend fun ensureMainRootResolved() {
        when (val res = repository.getMainRootFolder()) {
            is CipherSiloResult.Success -> {
                val root = res.value
                _state.update { s ->
                    if (s.breadcrumbs.size == 1 && s.breadcrumbs.first().first != root.folderId) {
                        s.copy(breadcrumbs = listOf(root.folderId to root.name))
                    } else if (s.breadcrumbs.size == 1 && s.breadcrumbs.first().second != root.name) {
                        s.copy(breadcrumbs = listOf(root.folderId to root.name))
                    } else {
                        s
                    }
                }
            }
            is CipherSiloResult.Failure -> Unit
        }
    }

    suspend fun refreshFromBucket() {
        _state.update { it.copy(isRefreshing = true) }
        val result = repository.refreshVaultFromBucket()
        ensureMainRootResolved()
        when (result) {
            is CipherSiloResult.Success -> _state.update {
                it.copy(isRefreshing = false, message = null)
            }
            is CipherSiloResult.Failure -> _state.update {
                it.copy(isRefreshing = false, message = result.error.message)
            }
        }
    }

    fun openSearch() {
        _state.update { it.copy(isSearchActive = true, selectedFileIds = emptySet()) }
    }

    fun closeSearch() {
        _state.update { it.copy(isSearchActive = false, searchQuery = "") }
    }

    fun updateSearchQuery(query: String) {
        _state.update { it.copy(searchQuery = query) }
    }

    fun openFolderFromSearch(folder: VaultFolder, knownFolders: List<VaultFolder>) {
        val byId = knownFolders.associateBy { it.folderId }
        val crumbs = mutableListOf<Pair<String, String>>()
        val visited = mutableSetOf<String>()
        var current: VaultFolder? = folder
        while (current != null && visited.add(current.folderId)) {
            crumbs.add(current.folderId to current.name)
            current = current.parentId?.let { byId[it] }
        }
        if (crumbs.isEmpty()) crumbs.add(folder.folderId to folder.name)
        _state.update {
            it.copy(
                breadcrumbs = crumbs.asReversed(),
                isSearchActive = false,
                searchQuery = "",
                selectedFileIds = emptySet(),
                message = null
            )
        }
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

    fun setFilter(filter: VaultMediaFilter, matchingFileIds: Set<String>? = null) {
        _state.update { s ->
            val prunedSelection = if (matchingFileIds != null) {
                s.selectedFileIds.intersect(matchingFileIds)
            } else {
                emptySet()
            }
            s.copy(activeFilter = filter, selectedFileIds = prunedSelection)
        }
    }

    fun selectAll(fileIds: Collection<String>) {
        _state.update { it.copy(selectedFileIds = fileIds.toSet()) }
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

    suspend fun createFolderInParent(parentId: String, name: String): CipherSiloResult<VaultFolder> =
        repository.createFolder(parentId, name)

    suspend fun moveFolder(folderId: String, newParentId: String, targetFolderName: String) {
        when (val res = repository.moveFolder(folderId, newParentId)) {
            is CipherSiloResult.Success -> _state.update {
                it.copy(message = "Moved \"${res.value.name}\" to $targetFolderName.")
            }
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
        when (val res = repository.moveFilesWithUndo(ids, targetFolderId)) {
            is CipherSiloResult.Success -> _state.update {
                it.copy(selectedFileIds = emptySet(), message = "Moved ${ids.size} file(s).")
            }
            is CipherSiloResult.Failure -> _state.update { it.copy(message = res.error.message) }
        }
    }

    suspend fun moveFilesWithUndo(
        fileIds: List<String>,
        targetFolderId: String,
        targetFolderName: String
    ): CipherSiloResult<MoveUndoToken> {
        if (fileIds.isEmpty()) return CipherSiloResult.Success(MoveUndoToken(emptyMap()))
        return when (val res = repository.moveFilesWithUndo(fileIds, targetFolderId)) {
            is CipherSiloResult.Success -> {
                val movedCount = res.value.previousFolderByFileId.size
                _state.update { s ->
                    if (movedCount > 0) {
                        val noun = if (movedCount == 1) "file" else "files"
                        s.copy(
                            selectedFileIds = s.selectedFileIds - fileIds.toSet(),
                            pendingUndoEvent = MoveUndoEvent(
                                token = res.value,
                                message = "Moved $movedCount $noun to $targetFolderName"
                            )
                        )
                    } else {
                        s.copy(
                            selectedFileIds = s.selectedFileIds - fileIds.toSet(),
                            message = "Already in $targetFolderName."
                        )
                    }
                }
                res
            }
            is CipherSiloResult.Failure -> {
                _state.update { it.copy(message = res.error.message) }
                res
            }
        }
    }

    suspend fun undoMove(token: MoveUndoToken) {
        when (val res = repository.undoMoveFiles(token)) {
            is CipherSiloResult.Success -> _state.update { it.copy(message = "Move undone.") }
            is CipherSiloResult.Failure -> _state.update { it.copy(message = res.error.message) }
        }
    }

    fun dismissUndoEvent() {
        _state.update { it.copy(pendingUndoEvent = null) }
    }

    suspend fun deleteFile(fileId: String) {
        when (val res = repository.deleteFiles(listOf(fileId))) {
            is CipherSiloResult.Success -> _state.update { s ->
                s.copy(selectedFileIds = s.selectedFileIds - fileId, message = "Deleted file from vault.")
            }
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

    suspend fun scanDeviceForLocalBackups(fromPickedFolder: Boolean = false) {
        _reconcileProgress.value = "Scanning device for backed-up files…"
        try {
            when (
                val res = repository.reconcileLocalMedia { matched, totalCloudOnly ->
                    _reconcileProgress.value = if (totalCloudOnly == 0) {
                        "All vault files already matched."
                    } else {
                        "Matching $matched / $totalCloudOnly…"
                    }
                }
            ) {
                is CipherSiloResult.Success -> {
                    val s = res.value
                    val msg = if (fromPickedFolder) {
                        when {
                            s.matchedCount > 0 -> {
                                val noun = if (s.matchedCount == 1) "file" else "files"
                                "Matched ${s.matchedCount} $noun in selected folder"
                            }
                            else -> "No new local matches found"
                        }
                    } else {
                        when {
                            s.matchedCount > 0 -> {
                                val noun = if (s.matchedCount == 1) "file" else "files"
                                "Matched ${s.matchedCount} $noun on this device."
                            }
                            s.remainingCloudOnlyCount == 0 -> "All files are already saved on this device."
                            else -> "No matching files found on this device."
                        }
                    }
                    _state.update { it.copy(message = msg) }
                }
                is CipherSiloResult.Failure -> _state.update { it.copy(message = res.error.message) }
            }
        } finally {
            _reconcileProgress.value = null
        }
    }

    suspend fun downloadFile(fileId: String) {
        when (val res = repository.enqueueDownloadsWithLocalCheck(listOf(fileId))) {
            is CipherSiloResult.Success -> {
                val out = res.value
                val msg = when {
                    out.queuedTasks.isEmpty() && out.alreadyLocalCount > 0 -> "Already saved on this device."
                    out.queuedTasks.isNotEmpty() -> "Downloading file…"
                    else -> "File unavailable."
                }
                _state.update { it.copy(message = msg) }
            }
            is CipherSiloResult.Failure -> _state.update { it.copy(message = res.error.message) }
        }
    }

    suspend fun downloadSelectedFiles() {
        val ids = _state.value.selectedFileIds.toList()
        if (ids.isEmpty()) return
        when (val res = repository.enqueueDownloadsWithLocalCheck(ids)) {
            is CipherSiloResult.Success -> {
                val out = res.value
                val msg = when {
                    out.queuedTasks.isEmpty() && out.alreadyLocalCount > 0 ->
                        if (out.alreadyLocalCount == 1) "Already saved on this device."
                        else "${out.alreadyLocalCount} files already saved on this device."
                    out.queuedTasks.isNotEmpty() && out.alreadyLocalCount > 0 ->
                        "Downloading ${out.queuedTasks.size} file(s); ${out.alreadyLocalCount} already on device."
                    else -> "Downloading ${out.queuedTasks.size} file(s)…"
                }
                _state.update { it.copy(selectedFileIds = emptySet(), message = msg) }
            }
            is CipherSiloResult.Failure -> _state.update { it.copy(message = res.error.message) }
        }
    }

    fun dismissMessage() {
        _state.update { it.copy(message = null) }
    }
}
