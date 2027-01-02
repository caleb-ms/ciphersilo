package com.calebms.ciphersilo.core.model

enum class ProviderPreset(
    val displayName: String,
    val defaultRegion: String,
    val defaultAddressingStyle: AddressingStyle
) {
    CLOUDFLARE_R2(
        displayName = "Cloudflare R2",
        defaultRegion = "auto",
        defaultAddressingStyle = AddressingStyle.PATH_STYLE
    ),
    AWS_S3(
        displayName = "AWS S3",
        defaultRegion = "us-east-1",
        defaultAddressingStyle = AddressingStyle.VIRTUAL_HOSTED
    ),
    BACKBLAZE_B2(
        displayName = "Backblaze B2",
        defaultRegion = "us-west-004",
        defaultAddressingStyle = AddressingStyle.VIRTUAL_HOSTED
    ),
    GCS(
        displayName = "Google Cloud Storage",
        defaultRegion = "auto",
        defaultAddressingStyle = AddressingStyle.PATH_STYLE
    ),
    WEBDAV(
        displayName = "WebDAV",
        defaultRegion = "webdav",
        defaultAddressingStyle = AddressingStyle.PATH_STYLE
    ),
    GOOGLE_DRIVE(
        displayName = "Google Drive",
        defaultRegion = "appDataFolder",
        defaultAddressingStyle = AddressingStyle.PATH_STYLE
    ),
    CUSTOM_S3(
        displayName = "Custom S3 / MinIO",
        defaultRegion = "us-east-1",
        defaultAddressingStyle = AddressingStyle.PATH_STYLE
    );

    val isWebDav: Boolean get() = this == WEBDAV
    val isGoogleDrive: Boolean get() = this == GOOGLE_DRIVE
}

enum class AddressingStyle {
    PATH_STYLE,
    VIRTUAL_HOSTED
}

/**
 * S3-compatible credentials with redacted [toString] to prevent accidental secret leaks in logs.
 */
data class StorageCredentials(
    val accessKeyId: String,
    val secretAccessKey: String,
    val sessionToken: String? = null,
    val oauthClientSecret: String? = null
) {
    override fun toString(): String =
        "StorageCredentials(accessKeyId=<redacted>, secretAccessKey=<redacted>, hasSessionToken=${sessionToken != null}, hasOAuthClientSecret=${!oauthClientSecret.isNullOrBlank()})"
}

data class BucketConfig(
    val preset: ProviderPreset,
    val endpointUrl: String,
    val bucketName: String,
    val region: String,
    val addressingStyle: AddressingStyle,
    val credentials: StorageCredentials
) {
    /** Deterministic Credential Manager identifier per Blueprint Section 5.3. */
    fun credentialManagerId(): String {
        if (preset == ProviderPreset.GOOGLE_DRIVE) {
            return "ciphersilo:${bucketName.ifBlank { "google-drive" }}"
        }
        if (preset == ProviderPreset.WEBDAV && bucketName.isBlank()) {
            val host = runCatching { java.net.URI(endpointUrl).host }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: "webdav"
            return "ciphersilo:$host"
        }
        return "ciphersilo:$bucketName"
    }

    override fun toString(): String =
        "BucketConfig(preset=$preset, endpointUrl=$endpointUrl, bucketName=$bucketName, region=$region, addressingStyle=$addressingStyle, credentials=<redacted>)"
}

data class ConnectionProbeResult(
    val bucketReachable: Boolean,
    val existingVaultDetected: Boolean,
    val vaultEnvelopeSummary: VaultEnvelopeSummary? = null
)
