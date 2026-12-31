package com.calebms.ciphersilo.feature.vault

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.core.model.VaultFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

const val MAX_IN_APP_TEXT_BYTES = 5L * 1024L * 1024L
const val TRUNCATED_PREVIEW_BYTES = 512 * 1024
internal const val METERED_DOCUMENT_CONFIRM_BYTES = 15L * 1024L * 1024L

enum class VaultViewerRoute {
    PHOTO,
    VIDEO,
    AUDIO,
    PDF,
    MARKDOWN,
    PLAIN_TEXT,
    EXTERNAL
}

internal val MARKDOWN_EXTENSIONS = setOf("md", "markdown")
internal val PLAIN_TEXT_EXTENSIONS = setOf(
    "txt", "log", "json", "csv", "xml", "yml", "yaml",
    "ini", "conf", "toml", "sh", "py", "kt", "js", "ts", "rs"
)
private val CODE_LIKE_EXTENSIONS = setOf(
    "log", "json", "csv", "xml", "yml", "yaml",
    "ini", "conf", "toml", "sh", "py", "kt", "js", "ts", "rs"
)
private val EXTERNAL_ONLY_EXTENSIONS = setOf(
    "docx", "doc", "pptx", "ppt", "xlsx", "xls", "odt", "ods", "odp", "rtf", "epub", "zip",
    "html", "htm"
)

private val MARKDOWN_MIMES = setOf("text/markdown", "text/x-markdown")
private val PLAIN_TEXT_MIMES = setOf(
    "text/plain",
    "text/csv",
    "text/xml",
    "application/xml",
    "application/json",
    "text/json",
    "application/x-yaml",
    "text/yaml",
    "text/x-shellscript",
    "application/x-sh",
    "text/x-python",
    "text/javascript",
    "application/javascript",
    "application/toml",
    "text/x-log",
    "text/x-kotlin",
    "text/x-rust"
)
private val CODE_LIKE_MIMES = setOf(
    "text/csv",
    "text/xml",
    "application/xml",
    "application/json",
    "text/json",
    "application/x-yaml",
    "text/yaml",
    "text/x-shellscript",
    "application/x-sh",
    "text/x-python",
    "text/javascript",
    "application/javascript",
    "application/toml",
    "text/x-log",
    "text/x-kotlin",
    "text/x-rust"
)

/**
 * Resolves how a tapped vault item should be opened.
 *
 * Precedence notes:
 * - Photos, videos, and audio use their existing media players.
 * - Markdown extensions/MIMEs are checked before `text/plain` so `.md` files served with
 *   `text/plain` still open in the native Markdown viewer.
 * - Office/archive/HTML formats always route to `EXTERNAL` (zero WebView, zero Office parsers).
 */
fun resolveVaultViewerRoute(mimeType: String, displayName: String): VaultViewerRoute {
    val normalizedMime = mimeType.trim().lowercase().substringBefore(';').trim()
    val ext = displayName.substringAfterLast('.', "").trim().lowercase()

    when (classifyMedia(normalizedMime, displayName)) {
        VaultMediaFilter.PHOTOS -> return VaultViewerRoute.PHOTO
        VaultMediaFilter.VIDEOS -> return VaultViewerRoute.VIDEO
        VaultMediaFilter.AUDIO -> return VaultViewerRoute.AUDIO
        else -> Unit
    }

    if (ext == "pdf" || normalizedMime == "application/pdf") {
        return VaultViewerRoute.PDF
    }
    if (ext in MARKDOWN_EXTENSIONS || normalizedMime in MARKDOWN_MIMES) {
        return VaultViewerRoute.MARKDOWN
    }
    if (ext in EXTERNAL_ONLY_EXTENSIONS) {
        return VaultViewerRoute.EXTERNAL
    }
    if (ext in PLAIN_TEXT_EXTENSIONS || normalizedMime in PLAIN_TEXT_MIMES) {
        return VaultViewerRoute.PLAIN_TEXT
    }
    return VaultViewerRoute.EXTERNAL
}

fun resolveVaultViewerRoute(file: VaultFile): VaultViewerRoute =
    resolveVaultViewerRoute(file.mimeType, file.displayName)

fun isCodeLikeTextFile(mimeType: String, displayName: String): Boolean {
    val normalizedMime = mimeType.trim().lowercase().substringBefore(';').trim()
    val ext = displayName.substringAfterLast('.', "").trim().lowercase()
    return ext in CODE_LIKE_EXTENSIONS || normalizedMime in CODE_LIKE_MIMES
}

fun isSafeExternalLinkUrl(url: String): Boolean {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return false
    val lower = trimmed.lowercase()
    if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return false
    return (lower.startsWith("https://") && lower.length > 8) ||
        (lower.startsWith("http://") && lower.length > 7) ||
        (lower.startsWith("mailto:") && lower.length > 7)
}

data class LoadedTextDocument(
    val text: String,
    val isTruncated: Boolean,
    val hadInvalidUtf8: Boolean,
    val totalBytes: Long
)

sealed interface TextLoadOutcome {
    data class Loaded(val document: LoadedTextDocument) : TextLoadOutcome
    data class TooLarge(val totalBytes: Long, val truncatedPreview: LoadedTextDocument) : TextLoadOutcome
    data class Error(val message: String) : TextLoadOutcome
}

/**
 * Safely reads and UTF-8-decodes a text or Markdown document from [input] with a hard memory cap.
 *
 * When a file exceeds [maxBytes], returns [TextLoadOutcome.TooLarge] with a safe [previewBytes]
 * truncated preview so the viewer can warn the user and offer "Open with..." or previewing anyway.
 */
fun loadTextDocumentFromStream(
    input: InputStream,
    knownSizeBytes: Long? = null,
    maxBytes: Long = MAX_IN_APP_TEXT_BYTES,
    previewBytes: Int = TRUNCATED_PREVIEW_BYTES
): TextLoadOutcome {
    val effectiveMax = maxBytes.coerceAtLeast(1L).coerceAtMost(Int.MAX_VALUE.toLong() - 1L).toInt()
    val effectivePreview = previewBytes.coerceIn(1, effectiveMax)

    return try {
        if (knownSizeBytes != null && knownSizeBytes > maxBytes) {
            val previewData = readUpToBytes(input, effectivePreview)
            val decoded = decodeUtf8Safely(previewData, trimIncompleteTail = previewData.size == effectivePreview)
            return TextLoadOutcome.TooLarge(
                totalBytes = knownSizeBytes,
                truncatedPreview = LoadedTextDocument(
                    text = decoded.first,
                    isTruncated = true,
                    hadInvalidUtf8 = decoded.second,
                    totalBytes = knownSizeBytes
                )
            )
        }

        val buffer = readUpToBytes(input, effectiveMax + 1)
        if (buffer.size > effectiveMax) {
            val previewSlice = buffer.copyOf(effectivePreview)
            val total = maxOf(knownSizeBytes ?: 0L, buffer.size.toLong())
            val decoded = decodeUtf8Safely(previewSlice, trimIncompleteTail = true)
            TextLoadOutcome.TooLarge(
                totalBytes = total,
                truncatedPreview = LoadedTextDocument(
                    text = decoded.first,
                    isTruncated = true,
                    hadInvalidUtf8 = decoded.second,
                    totalBytes = total
                )
            )
        } else {
            val total = buffer.size.toLong()
            val decoded = decodeUtf8Safely(buffer, trimIncompleteTail = false)
            TextLoadOutcome.Loaded(
                LoadedTextDocument(
                    text = decoded.first,
                    isTruncated = false,
                    hadInvalidUtf8 = decoded.second,
                    totalBytes = total
                )
            )
        }
    } catch (_: Throwable) {
        TextLoadOutcome.Error("Unable to read this file.")
    }
}

private fun readUpToBytes(input: InputStream, limit: Int): ByteArray {
    val out = ByteArrayOutputStream(minOf(limit, 16 * 1024))
    val chunk = ByteArray(16 * 1024)
    var remaining = limit
    while (remaining > 0) {
        val toRead = minOf(chunk.size, remaining)
        val read = input.read(chunk, 0, toRead)
        if (read <= 0) break
        out.write(chunk, 0, read)
        remaining -= read
    }
    return out.toByteArray()
}

internal fun decodeUtf8Safely(
    bytes: ByteArray,
    trimIncompleteTail: Boolean
): Pair<String, Boolean> {
    if (bytes.isEmpty()) return "" to false

    // Strip UTF-8 BOM if present so Markdown headings / JSON / parsers don't trip on U+FEFF.
    val startOffset = if (
        bytes.size >= 3 &&
        bytes[0] == 0xEF.toByte() &&
        bytes[1] == 0xBB.toByte() &&
        bytes[2] == 0xBF.toByte()
    ) {
        3
    } else {
        0
    }
    val endOffset = if (trimIncompleteTail) trimTrailingIncompleteUtf8(bytes, startOffset) else bytes.size
    val length = (endOffset - startOffset).coerceAtLeast(0)
    if (length == 0) return "" to false

    return try {
        val strict = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, startOffset, length))
            .toString()
        strict to false
    } catch (_: CharacterCodingException) {
        val lenient = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
            .decode(ByteBuffer.wrap(bytes, startOffset, length))
            .toString()
        lenient to true
    }
}

private fun trimTrailingIncompleteUtf8(bytes: ByteArray, startOffset: Int): Int {
    val end = bytes.size
    if (end <= startOffset) return startOffset
    var idx = end - 1
    var continuationCount = 0
    while (idx >= startOffset && continuationCount < 4 && (bytes[idx].toInt() and 0xC0) == 0x80) {
        idx--
        continuationCount++
    }
    if (idx < startOffset) return end
    val lead = bytes[idx].toInt() and 0xFF
    val expectedLen = when {
        lead and 0x80 == 0 -> 1
        lead and 0xE0 == 0xC0 -> 2
        lead and 0xF0 == 0xE0 -> 3
        lead and 0xF8 == 0xF0 -> 4
        else -> return end
    }
    val availableLen = end - idx
    return if (availableLen < expectedLen) idx else end
}

internal fun openReadOnlyFileDescriptor(context: Context, uriString: String): ParcelFileDescriptor? =
    runCatching {
        val uri = Uri.parse(uriString)
        if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
            ParcelFileDescriptor.open(File(uri.path!!), ParcelFileDescriptor.MODE_READ_ONLY)
        } else {
            context.contentResolver.openFileDescriptor(uri, "r")
        }
    }.getOrNull()

internal fun openInputStreamForUri(context: Context, uriString: String): InputStream? =
    runCatching {
        val uri = Uri.parse(uriString)
        if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
            File(uri.path!!).inputStream()
        } else {
            context.contentResolver.openInputStream(uri)
        }
    }.getOrNull()

internal fun queryFileLengthForUri(context: Context, uriString: String, fallbackBytes: Long): Long {
    val uri = Uri.parse(uriString)
    if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
        val len = File(uri.path!!).length()
        if (len > 0L) return len
    }
    return fallbackBytes
}

@Composable
internal fun DocumentDecryptionLoadingView(
    displayName: String,
    bytesDecrypted: Long,
    totalBytes: Long,
    modifier: Modifier = Modifier
) {
    val progress = if (totalBytes > 0L) {
        (bytesDecrypted.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
    } else {
        null
    }
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(40.dp),
            strokeWidth = 3.dp
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = "Decrypting document…",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = displayName,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(16.dp))
        if (progress != null) {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth(0.72f)
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "${formatPlainBytes(bytesDecrypted)} / ${formatPlainBytes(totalBytes)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(0.72f))
        }
    }
}

@Composable
internal fun DocumentErrorView(
    title: String,
    message: String,
    onOpenWith: (() -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Rounded.ErrorOutline,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(44.dp)
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (onOpenWith != null) {
                Button(onClick = onOpenWith) {
                    Icon(
                        imageVector = Icons.Rounded.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("Open with…")
                }
            }
            if (onRetry != null) {
                OutlinedButton(onClick = onRetry) {
                    Text("Retry")
                }
            }
        }
    }
}

@Composable
internal fun DocumentLargeFileGate(
    displayName: String,
    totalBytes: Long,
    previewBytes: Int = TRUNCATED_PREVIEW_BYTES,
    onPreviewTruncated: () -> Unit,
    onOpenWith: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Rounded.WarningAmber,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.size(44.dp)
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = "Large file (${formatPlainBytes(totalBytes)})",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "$displayName exceeds the ${formatPlainBytes(MAX_IN_APP_TEXT_BYTES)} in-app limit. " +
                "Open it in another app for the full file, or view a ${formatPlainBytes(previewBytes.toLong())} preview.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = onOpenWith) {
                Icon(
                    imageVector = Icons.Rounded.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text("Open with…")
            }
            OutlinedButton(onClick = onPreviewTruncated) {
                Text("Preview first ${formatPlainBytes(previewBytes.toLong())}")
            }
        }
    }
}

@Composable
internal fun DocumentNoticeBanner(
    text: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction) {
                    Text(actionLabel)
                }
            }
        }
    }
}
