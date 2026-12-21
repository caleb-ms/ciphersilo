package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.AddressingStyle
import com.calebms.ciphersilo.core.model.BucketConfig
import com.calebms.ciphersilo.core.model.ProviderPreset
import com.calebms.ciphersilo.core.model.StorageCredentials
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * Factory helpers for all four locked v1 S3-compatible provider presets (Blueprint Section 6.2).
 */
object ProviderPresets {
    private val B2_REGION_REGEX = Regex("s3\\.([a-z0-9-]+)\\.backblazeb2\\.com", RegexOption.IGNORE_CASE)

    fun cloudflareR2(
        accountId: String,
        bucketName: String,
        credentials: StorageCredentials
    ): BucketConfig {
        require(accountId.isNotBlank()) { "Cloudflare R2 accountId must not be blank" }
        require(bucketName.isNotBlank()) { "bucketName must not be blank" }
        return BucketConfig(
            preset = ProviderPreset.CLOUDFLARE_R2,
            endpointUrl = "https://${accountId.trim()}.r2.cloudflarestorage.com",
            bucketName = bucketName.trim(),
            region = "auto",
            addressingStyle = AddressingStyle.PATH_STYLE,
            credentials = credentials
        )
    }

    fun awsS3(
        region: String,
        bucketName: String,
        credentials: StorageCredentials
    ): BucketConfig {
        require(region.isNotBlank()) { "AWS region must not be blank" }
        require(bucketName.isNotBlank()) { "bucketName must not be blank" }
        return BucketConfig(
            preset = ProviderPreset.AWS_S3,
            endpointUrl = "https://s3.${region.trim()}.amazonaws.com",
            bucketName = bucketName.trim(),
            region = region.trim(),
            addressingStyle = AddressingStyle.VIRTUAL_HOSTED,
            credentials = credentials
        )
    }

    fun backblazeB2(
        endpointUrl: String,
        bucketName: String,
        credentials: StorageCredentials,
        addressingStyle: AddressingStyle = AddressingStyle.VIRTUAL_HOSTED
    ): BucketConfig {
        val trimmedEndpoint = endpointUrl.trim().trimEnd('/')
        val region = B2_REGION_REGEX.find(trimmedEndpoint)?.groupValues?.getOrNull(1)
            ?: ProviderPreset.BACKBLAZE_B2.defaultRegion
        require(bucketName.isNotBlank()) { "bucketName must not be blank" }
        return BucketConfig(
            preset = ProviderPreset.BACKBLAZE_B2,
            endpointUrl = trimmedEndpoint,
            bucketName = bucketName.trim(),
            region = region,
            addressingStyle = addressingStyle,
            credentials = credentials
        )
    }

    fun customS3(
        endpointUrl: String,
        bucketName: String,
        region: String = "us-east-1",
        addressingStyle: AddressingStyle = AddressingStyle.PATH_STYLE,
        credentials: StorageCredentials
    ): BucketConfig {
        require(endpointUrl.isNotBlank()) { "endpointUrl must not be blank" }
        require(bucketName.isNotBlank()) { "bucketName must not be blank" }
        return BucketConfig(
            preset = ProviderPreset.CUSTOM_S3,
            endpointUrl = endpointUrl.trim().trimEnd('/'),
            bucketName = bucketName.trim(),
            region = region.trim().ifEmpty { "us-east-1" },
            addressingStyle = addressingStyle,
            credentials = credentials
        )
    }
}

data class BuiltS3Url(
    val fullUrl: String,
    val hostHeader: String,
    val canonicalPath: String
)

/**
 * Builds properly encoded path-style or virtual-hosted S3 URLs and exact SigV4 `Host` headers
 * (omitting default ports 80/443 and preserving non-default ports such as `:9000` for MinIO).
 */
object S3UrlBuilder {
    fun buildUrl(
        config: BucketConfig,
        key: String?,
        queryParams: List<Pair<String, String>> = emptyList()
    ): BuiltS3Url {
        val base = config.endpointUrl.trimEnd('/').toHttpUrl()
        val scheme = base.scheme
        val isDefaultPort = (scheme == "http" && base.port == 80) || (scheme == "https" && base.port == 443)
        val portSuffix = if (isDefaultPort) "" else ":${base.port}"

        val effectiveHost = when (config.addressingStyle) {
            AddressingStyle.PATH_STYLE -> base.host
            AddressingStyle.VIRTUAL_HOSTED -> "${config.bucketName}.${base.host}"
        }
        val hostHeader = "$effectiveHost$portSuffix"

        val basePath = base.encodedPath.trimEnd('/')
        val cleanKey = key?.trimStart('/')
        val rawPath = when (config.addressingStyle) {
            AddressingStyle.PATH_STYLE -> buildString {
                if (basePath.isNotEmpty()) append(basePath)
                append('/').append(config.bucketName)
                if (!cleanKey.isNullOrEmpty()) {
                    append('/').append(cleanKey)
                }
            }
            AddressingStyle.VIRTUAL_HOSTED -> buildString {
                if (basePath.isNotEmpty()) append(basePath)
                append('/')
                if (!cleanKey.isNullOrEmpty()) {
                    append(cleanKey)
                }
            }
        }

        val canonicalPath = AwsSigV4Signer.canonicalizeUri(rawPath)
        val queryString = AwsSigV4Signer.canonicalQueryString(queryParams)
        val fullUrl = buildString {
            append(scheme).append("://").append(hostHeader).append(canonicalPath)
            if (queryString.isNotEmpty()) {
                append('?').append(queryString)
            }
        }
        return BuiltS3Url(
            fullUrl = fullUrl,
            hostHeader = hostHeader,
            canonicalPath = canonicalPath
        )
    }
}
