package com.calebms.ciphersilo.feature.vault

import com.calebms.ciphersilo.core.model.VaultFile

enum class VaultMediaFilter(val label: String) {
    ALL("All"),
    PHOTOS("Photos"),
    VIDEOS("Videos"),
    AUDIO("Audio"),
    FILES("Files")
}

private val PHOTO_EXTENSIONS = setOf(
    "jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "avif", "dng"
)

private val VIDEO_EXTENSIONS = setOf(
    "mp4", "mkv", "mov", "webm", "3gp", "m4v"
)

private val AUDIO_EXTENSIONS = setOf(
    "mp3", "m4a", "wav", "ogg", "opus", "flac", "aac", "amr", "wma", "weba"
)

/**
 * Classifies a file into Photos / Videos / Audio / Files using MIME type first, falling back to
 * lowercase filename extension when MIME type is blank or `application/octet-stream`.
 */
fun classifyMedia(mimeType: String, displayName: String): VaultMediaFilter {
    val normalizedMime = mimeType.trim().lowercase()
    if (normalizedMime.isNotEmpty() && normalizedMime != "application/octet-stream") {
        if (normalizedMime.startsWith("image/")) return VaultMediaFilter.PHOTOS
        if (normalizedMime.startsWith("video/")) return VaultMediaFilter.VIDEOS
        if (normalizedMime.startsWith("audio/")) return VaultMediaFilter.AUDIO
        return VaultMediaFilter.FILES
    }
    val ext = displayName.substringAfterLast('.', "").trim().lowercase()
    return when {
        ext in PHOTO_EXTENSIONS -> VaultMediaFilter.PHOTOS
        ext in VIDEO_EXTENSIONS -> VaultMediaFilter.VIDEOS
        ext in AUDIO_EXTENSIONS -> VaultMediaFilter.AUDIO
        else -> VaultMediaFilter.FILES
    }
}

fun classifyVaultFile(file: VaultFile): VaultMediaFilter =
    classifyMedia(file.mimeType, file.displayName)

fun VaultMediaFilter.matches(file: VaultFile): Boolean = when (this) {
    VaultMediaFilter.ALL -> true
    VaultMediaFilter.PHOTOS -> classifyVaultFile(file) == VaultMediaFilter.PHOTOS
    VaultMediaFilter.VIDEOS -> classifyVaultFile(file) == VaultMediaFilter.VIDEOS
    VaultMediaFilter.AUDIO -> classifyVaultFile(file) == VaultMediaFilter.AUDIO
    VaultMediaFilter.FILES -> classifyVaultFile(file) == VaultMediaFilter.FILES
}
