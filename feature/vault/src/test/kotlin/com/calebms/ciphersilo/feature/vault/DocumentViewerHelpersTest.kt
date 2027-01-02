package com.calebms.ciphersilo.feature.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class DocumentViewerHelpersTest {

    @Test
    fun routesPdfMarkdownTextMediaAndExternalFormatsProperly() {
        // Media players remain unchanged
        assertEquals(VaultViewerRoute.PHOTO, resolveVaultViewerRoute("image/jpeg", "pic.jpg"))
        assertEquals(VaultViewerRoute.VIDEO, resolveVaultViewerRoute("video/mp4", "clip.mp4"))
        assertEquals(VaultViewerRoute.AUDIO, resolveVaultViewerRoute("audio/mpeg", "track.mp3"))

        // PDF
        assertEquals(VaultViewerRoute.PDF, resolveVaultViewerRoute("application/pdf", "report.pdf"))
        assertEquals(VaultViewerRoute.PDF, resolveVaultViewerRoute("application/octet-stream", "REPORT.PDF"))

        // Markdown takes precedence over text/plain
        assertEquals(VaultViewerRoute.MARKDOWN, resolveVaultViewerRoute("text/markdown", "README.md"))
        assertEquals(VaultViewerRoute.MARKDOWN, resolveVaultViewerRoute("text/x-markdown", "notes"))
        assertEquals(VaultViewerRoute.MARKDOWN, resolveVaultViewerRoute("text/plain", "changelog.md"))
        assertEquals(VaultViewerRoute.MARKDOWN, resolveVaultViewerRoute("application/octet-stream", "guide.MARKDOWN"))

        // All required plain text extensions
        val plainExtensions = listOf(
            "txt", "log", "json", "csv", "xml", "yml", "yaml",
            "ini", "conf", "toml", "sh", "py", "kt", "js", "ts", "rs"
        )
        for (ext in plainExtensions) {
            assertEquals(
                "Expected PLAIN_TEXT for .$ext",
                VaultViewerRoute.PLAIN_TEXT,
                resolveVaultViewerRoute("application/octet-stream", "sample.$ext")
            )
        }
        assertEquals(VaultViewerRoute.PLAIN_TEXT, resolveVaultViewerRoute("text/plain; charset=utf-8", "notes"))

        // Unsupported / Office / HTML route externally (zero WebView, zero Office parsers)
        val externalFiles = listOf(
            "spec.docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "legacy.doc" to "application/msword",
            "deck.pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "legacy.ppt" to "application/vnd.ms-powerpoint",
            "sheet.xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "page.html" to "text/html",
            "archive.zip" to "application/zip",
            "mystery.bin" to "application/octet-stream"
        )
        for ((name, mime) in externalFiles) {
            assertEquals(
                "Expected EXTERNAL for $name ($mime)",
                VaultViewerRoute.EXTERNAL,
                resolveVaultViewerRoute(mime, name)
            )
        }
    }

    @Test
    fun detectsCodeLikeFilesForMonospaceDefault() {
        assertFalse(isCodeLikeTextFile("text/plain", "notes.txt"))
        assertTrue(isCodeLikeTextFile("application/octet-stream", "app.log"))
        assertTrue(isCodeLikeTextFile("application/json", "config.json"))
        assertTrue(isCodeLikeTextFile("application/octet-stream", "Main.kt"))
        assertTrue(isCodeLikeTextFile("application/octet-stream", "docker-compose.yml"))
        assertTrue(isCodeLikeTextFile("text/csv", "export.csv"))
    }

    @Test
    fun validatesSafeExternalLinkSchemes() {
        assertTrue(isSafeExternalLinkUrl("https://ciphersilo.calebms.com/docs"))
        assertTrue(isSafeExternalLinkUrl("http://example.com"))
        assertTrue(isSafeExternalLinkUrl("mailto:support@example.com"))

        assertFalse(isSafeExternalLinkUrl("javascript:alert(1)"))
        assertFalse(isSafeExternalLinkUrl("file:///etc/passwd"))
        assertFalse(isSafeExternalLinkUrl("content://com.calebms.ciphersilo.fileprovider/secret"))
        assertFalse(isSafeExternalLinkUrl("data:text/html,<script>alert(1)</script>"))
        assertFalse(isSafeExternalLinkUrl("https://example.com\nbad"))
        assertFalse(isSafeExternalLinkUrl("   "))
    }

    @Test
    fun decodesValidUtf8AndStripsBom() {
        val bomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "Hello CipherSilo — 🔐".toByteArray(Charsets.UTF_8)
        val outcome = loadTextDocumentFromStream(ByteArrayInputStream(bomBytes))
        assertTrue(outcome is TextLoadOutcome.Loaded)
        val doc = (outcome as TextLoadOutcome.Loaded).document
        assertEquals("Hello CipherSilo — 🔐", doc.text)
        assertFalse(doc.isTruncated)
        assertFalse(doc.hadInvalidUtf8)
    }

    @Test
    fun replacesInvalidUtf8BytesAndFlagsWarning() {
        val badBytes = byteArrayOf('A'.code.toByte(), 0xFF.toByte(), 0xFE.toByte(), 'B'.code.toByte())
        val outcome = loadTextDocumentFromStream(ByteArrayInputStream(badBytes))
        assertTrue(outcome is TextLoadOutcome.Loaded)
        val doc = (outcome as TextLoadOutcome.Loaded).document
        assertTrue(doc.hadInvalidUtf8)
        assertTrue(doc.text.startsWith("A"))
        assertTrue(doc.text.endsWith("B"))
    }

    @Test
    fun enforcesSizeCapWithTruncatedPreviewWithoutFalseUtf8Warning() {
        // 4-byte emoji repeated; choose previewBytes splitting mid-codepoint.
        val payload = "🔐".repeat(20).toByteArray(Charsets.UTF_8) // 80 bytes
        val outcome = loadTextDocumentFromStream(
            input = ByteArrayInputStream(payload),
            knownSizeBytes = payload.size.toLong(),
            maxBytes = 40L,
            previewBytes = 10 // cuts inside 3rd emoji (bytes 8..11)
        )
        assertTrue(outcome is TextLoadOutcome.TooLarge)
        val tooLarge = outcome as TextLoadOutcome.TooLarge
        assertEquals(80L, tooLarge.totalBytes)
        assertTrue(tooLarge.truncatedPreview.isTruncated)
        assertFalse(tooLarge.truncatedPreview.hadInvalidUtf8)
        assertEquals("🔐🔐", tooLarge.truncatedPreview.text)

        // Same enforcement when knownSizeBytes is null
        val unknownSizeOutcome = loadTextDocumentFromStream(
            input = ByteArrayInputStream(payload),
            knownSizeBytes = null,
            maxBytes = 40L,
            previewBytes = 12
        )
        assertTrue(unknownSizeOutcome is TextLoadOutcome.TooLarge)
        val preview = (unknownSizeOutcome as TextLoadOutcome.TooLarge).truncatedPreview
        assertTrue(preview.isTruncated)
        assertFalse(preview.hadInvalidUtf8)
        assertEquals("🔐🔐🔐", preview.text)
    }
}
