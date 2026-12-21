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
    CUSTOM_S3(
        displayName = "Custom S3 / MinIO",
        defaultRegion = "us-east-1",
        defaultAddressingStyle = AddressingStyle.PATH_STYLE
    )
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
    val sessionToken: String? = null
) {
    override fun toString(): String =
        "StorageCredentials(accessKeyId=<redacted>, secretAccessKey=<redacted>, hasSessionToken=${sessionToken != null})"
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
    fun credentialManagerId(): String = "ciphersilo:$bucketName"

    override fun toString(): String =
        "BucketConfig(preset=$preset, endpointUrl=$endpointUrl, bucketName=$bucketName, region=$region, addressingStyle=$addressingStyle, credentials=<redacted>)"
}

data class ConnectionProbeResult(
    val bucketReachable: Boolean,
    val existingVaultDetected: Boolean,
    val vaultEnvelopeSummary: VaultEnvelopeSummary? = null
)
