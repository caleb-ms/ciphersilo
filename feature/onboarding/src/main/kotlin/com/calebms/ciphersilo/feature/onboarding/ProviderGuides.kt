package com.calebms.ciphersilo.feature.onboarding

import com.calebms.ciphersilo.core.model.ProviderPreset

data class ProviderSetupGuide(
    val preset: ProviderPreset,
    val subtitle: String,
    val recommended: Boolean,
    val steps: List<String>
)

object ProviderGuides {
    private val guides: Map<ProviderPreset, ProviderSetupGuide> = mapOf(
        ProviderPreset.CLOUDFLARE_R2 to ProviderSetupGuide(
            preset = ProviderPreset.CLOUDFLARE_R2,
            subtitle = "Zero egress fees — recommended default",
            recommended = true,
            steps = listOf(
                "Create a private R2 bucket in your Cloudflare dashboard.",
                "Create an R2 API Token scoped to Object Read & Write on that single bucket.",
                "Copy your Account ID (for https://<accountId>.r2.cloudflarestorage.com) and bucket name.",
                "Keys are stored only in your phone's hardware-backed Android Keystore."
            )
        ),
        ProviderPreset.AWS_S3 to ProviderSetupGuide(
            preset = ProviderPreset.AWS_S3,
            subtitle = "Industry-standard regional object storage",
            recommended = false,
            steps = listOf(
                "Create a private S3 bucket with Block Public Access enabled.",
                "Create an IAM user with a least-privilege policy scoped strictly to your bucket ARN.",
                "Note your bucket region (e.g. eu-west-1, us-east-1) and bucket name.",
                "Keys are stored only in your phone's hardware-backed Android Keystore."
            )
        ),
        ProviderPreset.BACKBLAZE_B2 to ProviderSetupGuide(
            preset = ProviderPreset.BACKBLAZE_B2,
            subtitle = "Low-cost storage — lock-free journal compatible",
            recommended = false,
            steps = listOf(
                "Create a private Backblaze B2 bucket and copy its S3 Endpoint URL.",
                "Create an Application Key restricted to that single bucket.",
                "Paste the endpoint (https://s3.<region>.backblazeb2.com), bucket name, and key pair.",
                "Keys are stored only in your phone's hardware-backed Android Keystore."
            )
        ),
        ProviderPreset.CUSTOM_S3 to ProviderSetupGuide(
            preset = ProviderPreset.CUSTOM_S3,
            subtitle = "Self-hosted MinIO, Ceph, or compatible S3 API",
            recommended = false,
            steps = listOf(
                "Ensure your S3-compatible bucket is private and reachable over HTTPS (or local MinIO).",
                "Generate bucket-scoped access and secret keys.",
                "Enter your endpoint URL, bucket name, region (default us-east-1), and addressing style.",
                "Keys are stored only in your phone's hardware-backed Android Keystore."
            )
        )
    )

    fun all(): List<ProviderSetupGuide> = listOf(
        guides.getValue(ProviderPreset.CLOUDFLARE_R2),
        guides.getValue(ProviderPreset.AWS_S3),
        guides.getValue(ProviderPreset.BACKBLAZE_B2),
        guides.getValue(ProviderPreset.CUSTOM_S3)
    )

    fun forPreset(preset: ProviderPreset): ProviderSetupGuide = guides.getValue(preset)
}
