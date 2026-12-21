package com.calebms.ciphersilo.feature.onboarding

import com.calebms.ciphersilo.core.model.ProviderPreset

data class ProviderGuideCard(
    val title: String,
    val bullets: List<String>,
    val warningNote: String? = null
)

data class ProviderSetupGuide(
    val preset: ProviderPreset,
    val subtitle: String,
    val recommended: Boolean,
    val cards: List<ProviderGuideCard>,
    val optionalJsonSnippetTitle: String? = null,
    val optionalJsonSnippet: String? = null,
    val steps: List<String> = cards.map { it.title }
)

object ProviderGuides {

    val AWS_REGIONS: List<String> = listOf(
        "us-east-1",
        "us-east-2",
        "us-west-1",
        "us-west-2",
        "eu-west-1",
        "eu-west-2",
        "eu-central-1",
        "eu-north-1",
        "ap-southeast-1",
        "ap-southeast-2",
        "ap-northeast-1",
        "ap-south-1",
        "ca-central-1",
        "sa-east-1",
        "af-south-1",
        "me-central-1"
    )

    private const val AWS_MINIMAL_IAM_POLICY = """{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Action": [
        "s3:ListBucket"
      ],
      "Resource": "arn:aws:s3:::YOUR-BUCKET-NAME"
    },
    {
      "Effect": "Allow",
      "Action": [
        "s3:GetObject",
        "s3:PutObject",
        "s3:DeleteObject",
        "s3:AbortMultipartUpload",
        "s3:ListMultipartUploadParts"
      ],
      "Resource": "arn:aws:s3:::YOUR-BUCKET-NAME/*"
    }
  ]
}"""

    private val guides: Map<ProviderPreset, ProviderSetupGuide> = mapOf(
        ProviderPreset.CLOUDFLARE_R2 to ProviderSetupGuide(
            preset = ProviderPreset.CLOUDFLARE_R2,
            subtitle = "Zero egress fees — recommended default",
            recommended = true,
            cards = listOf(
                ProviderGuideCard(
                    title = "Create a Private R2 Bucket",
                    bullets = listOf(
                        "Open Cloudflare Dashboard → R2 Object Storage → Create bucket.",
                        "Pick a name, choose Location: Automatic, and leave public access off.",
                        "On the R2 Overview page, copy your Account ID (CipherSilo builds https://<accountId>.r2.cloudflarestorage.com for you)."
                    )
                ),
                ProviderGuideCard(
                    title = "Create an R2 API Token",
                    bullets = listOf(
                        "Go to R2 → Manage R2 API Tokens → Create API token.",
                        "Permissions: Object Read & Write.",
                        "Specify bucket(s): Apply to only your CipherSilo bucket."
                    )
                ),
                ProviderGuideCard(
                    title = "Copy the S3 Credentials (Not the Token Value)",
                    bullets = listOf(
                        "On the confirmation screen, copy Access Key ID and Secret Access Key.",
                        "Do not copy the top \"Token value\" field — that's for Cloudflare's REST API, not S3."
                    ),
                    warningNote = "Cloudflare only shows Secret Access Key once. If you leave that screen without copying it, delete the token and create a new one."
                ),
                ProviderGuideCard(
                    title = "Paste & Test Connection",
                    bullets = listOf(
                        "Enter your Account ID, Bucket Name, Access Key ID, and Secret Access Key.",
                        "Region is locked to auto automatically. Keys are stored only in Android Keystore."
                    )
                )
            )
        ),
        ProviderPreset.BACKBLAZE_B2 to ProviderSetupGuide(
            preset = ProviderPreset.BACKBLAZE_B2,
            subtitle = "Low-cost storage — lock-free journal compatible",
            recommended = false,
            cards = listOf(
                ProviderGuideCard(
                    title = "Create a Private Bucket",
                    bullets = listOf(
                        "Open Backblaze B2 → Buckets → Create a Bucket.",
                        "Name it anything unique (e.g., my-ciphersilo-backup), set Files in Bucket are: Private, and leave encryption at default.",
                        "Copy the Bucket Name and Endpoint shown on the bucket card (starts with https://s3.)."
                    )
                ),
                ProviderGuideCard(
                    title = "Create a Bucket-Scoped Application Key",
                    bullets = listOf(
                        "Go to Application Keys → Add a New Application Key.",
                        "Give it any name (e.g., ciphersilo-phone).",
                        "Allow access to Bucket(s): Select only your new backup bucket.",
                        "Type of Access: Read and Write."
                    )
                ),
                ProviderGuideCard(
                    title = "Copy keyID and applicationKey Immediately",
                    bullets = listOf(
                        "You do not need keyName — ignore it; it's just a label."
                    ),
                    warningNote = "Backblaze only displays applicationKey once. If you closed that dialog and only see keyID, keyName, and bucketName, delete the key and create a new one."
                ),
                ProviderGuideCard(
                    title = "Paste & Test Connection",
                    bullets = listOf(
                        "Paste your Endpoint, Bucket Name, keyID, and applicationKey.",
                        "CipherSilo detects the region automatically from the endpoint URL."
                    )
                )
            )
        ),
        ProviderPreset.AWS_S3 to ProviderSetupGuide(
            preset = ProviderPreset.AWS_S3,
            subtitle = "Industry-standard regional object storage",
            recommended = false,
            cards = listOf(
                ProviderGuideCard(
                    title = "Create a Private S3 Bucket",
                    bullets = listOf(
                        "Open AWS Console → S3 → Create bucket.",
                        "Pick a globally unique name, note your AWS Region (e.g., eu-west-1), and keep Block all public access turned ON."
                    )
                ),
                ProviderGuideCard(
                    title = "Create a Scoped IAM Policy",
                    bullets = listOf(
                        "Open IAM → Policies → Create policy → JSON and paste the minimal policy below (replace YOUR-BUCKET-NAME).",
                        "Permissions needed: s3:ListBucket, s3:GetObject, s3:PutObject, s3:DeleteObject, s3:AbortMultipartUpload, s3:ListMultipartUploadParts."
                    )
                ),
                ProviderGuideCard(
                    title = "Create an IAM User & Access Key",
                    bullets = listOf(
                        "Open IAM → Users → Create user → attach your new policy directly.",
                        "Go to Security credentials → Create access key → choose Other (or Application running outside AWS)."
                    )
                ),
                ProviderGuideCard(
                    title = "Copy Keys Once & Test",
                    bullets = listOf(
                        "Select the exact same Region as your bucket, enter the bucket name, and tap Test Connection."
                    ),
                    warningNote = "AWS only displays Secret access key once (or downloadable as CSV). Save it immediately before closing the screen."
                )
            ),
            optionalJsonSnippetTitle = "Minimal Bucket-Scoped IAM Policy (JSON)",
            optionalJsonSnippet = AWS_MINIMAL_IAM_POLICY
        ),
        ProviderPreset.CUSTOM_S3 to ProviderSetupGuide(
            preset = ProviderPreset.CUSTOM_S3,
            subtitle = "Self-hosted MinIO, Ceph, or compatible S3 API",
            recommended = false,
            cards = listOf(
                ProviderGuideCard(
                    title = "Verify Private S3 Endpoint",
                    bullets = listOf(
                        "Ensure your S3-compatible server is reachable over HTTPS (or local http://127.0.0.1:9000 for MinIO testing).",
                        "Create a private bucket dedicated to CipherSilo."
                    )
                ),
                ProviderGuideCard(
                    title = "Generate Bucket-Scoped Keys",
                    bullets = listOf(
                        "Create an access key pair with Read & Write access limited to your backup bucket."
                    ),
                    warningNote = "Copy your secret key immediately when creating credentials — most S3 servers only display it once."
                ),
                ProviderGuideCard(
                    title = "Configure Region & Addressing",
                    bullets = listOf(
                        "Set region (default us-east-1) and pick Path-style (typical for MinIO) or Virtual-hosted addressing."
                    )
                ),
                ProviderGuideCard(
                    title = "Paste & Test Connection",
                    bullets = listOf(
                        "Keys are stored only in your phone's hardware-backed Android Keystore."
                    )
                )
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
