package com.calebms.ciphersilo

import com.calebms.ciphersilo.core.model.UsageSummary

/**
 * Formats an aggregate, strictly redacted usage report suitable for sharing or debugging.
 *
 * Security invariant: contains ONLY aggregate counts and byte totals — NEVER bucket URLs,
 * access keys, secret keys, passphrases, recovery words, or filenames.
 */
fun formatRedactedUsageReport(
    summary: UsageSummary,
    flavor: String,
    versionName: String,
    isWebDav: Boolean = false,
    isGoogleDrive: Boolean = false
): String {
    val totalOps = summary.classAOps + summary.classBOps + summary.freeOps
    return buildString {
        appendLine("CipherSilo Redacted Usage Report")
        appendLine("Version: $versionName ($flavor)")
        appendLine("Timeframe: ${summary.timeframe.name}")
        appendLine("Total Files: ${summary.totalFiles}")
        appendLine("Vault Size (Plain): ${summary.totalVaultPlainBytes} bytes")
        appendLine("Vault Size (Encrypted): ${summary.totalVaultEncryptedBytes} bytes")
        appendLine("Requests Total: $totalOps")
        when {
            isGoogleDrive -> {
                appendLine("Upload / Update Requests: ${summary.classAOps}")
                appendLine("Read / List Requests: ${summary.classBOps}")
                appendLine("Delete Requests: ${summary.freeOps}")
            }
            isWebDav -> {
                appendLine("Write Requests: ${summary.classAOps}")
                appendLine("Read Requests: ${summary.classBOps}")
                appendLine("Delete Requests: ${summary.freeOps}")
            }
            else -> {
                appendLine("Class A Ops: ${summary.classAOps}")
                appendLine("Class B Ops: ${summary.classBOps}")
                appendLine("Free Ops: ${summary.freeOps}")
            }
        }
        appendLine("Bytes Uploaded: ${summary.bytesUploaded}")
        appendLine("Bytes Downloaded: ${summary.bytesDownloaded}")
    }.trimEnd()
}
