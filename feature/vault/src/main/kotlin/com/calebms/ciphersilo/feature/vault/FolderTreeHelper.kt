package com.calebms.ciphersilo.feature.vault

import com.calebms.ciphersilo.core.model.VaultFolder
import java.util.ArrayDeque

data class FolderTreeNode(
    val folder: VaultFolder,
    val depth: Int
)

/**
 * Flattens all active folders into an indented hierarchy starting at `Main` (or any root folder),
 * guarded against accidental cycles.
 */
fun buildFlattenedFolderTree(allFolders: List<VaultFolder>): List<FolderTreeNode> {
    val active = allFolders.filter { !it.isDeleted }
    if (active.isEmpty()) return emptyList()

    val childrenByParent = active.groupBy { it.parentId }
    val roots = active
        .filter { it.isMainRoot || it.parentId == null }
        .sortedWith(compareByDescending<VaultFolder> { it.isMainRoot }.thenBy { it.name.lowercase() })

    val visited = mutableSetOf<String>()
    val result = mutableListOf<FolderTreeNode>()

    fun visit(folder: VaultFolder, depth: Int) {
        if (!visited.add(folder.folderId)) return
        result.add(FolderTreeNode(folder, depth))
        val children = childrenByParent[folder.folderId].orEmpty()
            .sortedBy { it.name.lowercase() }
        for (child in children) {
            visit(child, depth + 1)
        }
    }

    for (root in roots) {
        visit(root, 0)
    }
    // Include any orphaned folders defensively so nothing is hidden.
    for (folder in active.sortedBy { it.name.lowercase() }) {
        if (folder.folderId !in visited) {
            visit(folder, 0)
        }
    }
    return result
}

/**
 * Returns the set of folder IDs that cannot be selected as the new parent when moving
 * [movingFolderId]: itself, its current parent, and all descendants (preventing cycles & no-ops).
 */
fun collectInvalidFolderMoveTargets(
    allFolders: List<VaultFolder>,
    movingFolderId: String
): Set<String> {
    val active = allFolders.filter { !it.isDeleted }
    val byId = active.associateBy { it.folderId }
    val childrenByParent = active.groupBy { it.parentId }

    val invalid = mutableSetOf<String>()
    invalid.add(movingFolderId)
    byId[movingFolderId]?.parentId?.let { invalid.add(it) }

    val queue = ArrayDeque<String>()
    queue.add(movingFolderId)
    val visited = mutableSetOf(movingFolderId)
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        for (child in childrenByParent[current].orEmpty()) {
            if (visited.add(child.folderId)) {
                invalid.add(child.folderId)
                queue.add(child.folderId)
            }
        }
    }
    return invalid
}

/** Resolves a human-readable path such as `"Main / Trips / 2026"` for metadata display. */
fun resolveFolderPath(allFolders: List<VaultFolder>, folderId: String): String {
    val byId = allFolders.associateBy { it.folderId }
    val segments = mutableListOf<String>()
    val visited = mutableSetOf<String>()
    var currentId: String? = folderId
    while (currentId != null && visited.add(currentId)) {
        val folder = byId[currentId] ?: break
        segments.add(folder.name)
        currentId = folder.parentId
    }
    return if (segments.isEmpty()) "Main" else segments.asReversed().joinToString(" / ")
}
