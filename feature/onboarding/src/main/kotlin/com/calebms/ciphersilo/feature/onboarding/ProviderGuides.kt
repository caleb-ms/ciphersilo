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

    val GCS_REGIONS: List<String> = listOf(
        "auto",
        "us-central1",
        "us-east1",
        "us-west1",
        "europe-west1",
        "europe-west4",
        "asia-east1",
        "asia-southeast1",
        "australia-southeast1"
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
        ProviderPreset.GCS to ProviderSetupGuide(
            preset = ProviderPreset.GCS,
            subtitle = "S3 interoperability via HMAC keys — zero OAuth or GMS",
            recommended = false,
            cards = listOf(
                ProviderGuideCard(
                    title = "Create a Private GCS Bucket",
                    bullets = listOf(
                        "Open Google Cloud Console → Cloud Storage → Buckets → Create a private bucket.",
                        "Keep Enforce public access prevention enabled.",
                        "Billing must be enabled on the GCP project to create active buckets."
                    )
                ),
                ProviderGuideCard(
                    title = "Open Interoperability Settings",
                    bullets = listOf(
                        "Go to Cloud Storage → Settings → Interoperability tab."
                    )
                ),
                ProviderGuideCard(
                    title = "Create a Service Account HMAC Key",
                    bullets = listOf(
                        "Under Service account HMAC, click + Create a key for a service account.",
                        "Recommended over user-account HMAC keys so permissions can be scoped strictly to one bucket."
                    )
                ),
                ProviderGuideCard(
                    title = "Grant Bucket-Level Permissions",
                    bullets = listOf(
                        "Grant that service account Storage Object Admin (or equivalent read/write/list/delete access) for that specific bucket only."
                    )
                ),
                ProviderGuideCard(
                    title = "Copy HMAC Keys & Connect",
                    bullets = listOf(
                        "Copy the Access key and Secret, then paste them into CipherSilo along with your Bucket name.",
                        "GCS HMAC keys give CipherSilo S3-compatible access without OAuth or Google Play Services."
                    ),
                    warningNote = "Google only displays the HMAC Secret once when created. Save it securely before closing the dialog."
                )
            )
        ),
        ProviderPreset.WEBDAV to ProviderSetupGuide(
            preset = ProviderPreset.WEBDAV,
            subtitle = "Nextcloud, ownCloud, Synology NAS, Hetzner, or self-hosted",
            recommended = false,
            cards = listOf(
                ProviderGuideCard(
                    title = "Choose a WebDAV Host",
                    bullets = listOf(
                        "Use Nextcloud, ownCloud, Synology NAS, Hetzner Storage Box, or any self-hosted WebDAV server."
                    )
                ),
                ProviderGuideCard(
                    title = "Create a Dedicated App Password",
                    bullets = listOf(
                        "Recommended over your main account password.",
                        "In Nextcloud: Settings → Security → Devices & sessions → Create new app password."
                    )
                ),
                ProviderGuideCard(
                    title = "Find Your WebDAV URL",
                    bullets = listOf(
                        "Example (Nextcloud): https://cloud.example.com/remote.php/dav/files/YOUR_USERNAME/"
                    )
                ),
                ProviderGuideCard(
                    title = "Optional: Create an Empty Vault Folder",
                    bullets = listOf(
                        "Create an empty folder like CipherSilo so your encrypted vault files stay isolated from your other files."
                    )
                ),
                ProviderGuideCard(
                    title = "Enter Credentials & Test Connection",
                    bullets = listOf(
                        "Enter the URL, Username, and App Password in CipherSilo and tap Test Connection.",
                        "CipherSilo only creates and reads encrypted files inside the selected WebDAV path."
                    ),
                    warningNote = "HTTPS is required in release builds to protect your credentials and metadata in transit."
                )
            )
        ),
        ProviderPreset.SFTP to ProviderSetupGuide(
            preset = ProviderPreset.SFTP,
            subtitle = "Any VPS, NAS, or home server over SSH / SFTP",
            recommended = false,
            cards = listOf(
                ProviderGuideCard(
                    title = "Confirm SSH / SFTP Access",
                    bullets = listOf(
                        "Make sure your server, NAS, or VPS has SSH / SFTP enabled (default port 22, or your custom port)."
                    )
                ),
                ProviderGuideCard(
                    title = "Pick a Dedicated Vault Folder",
                    bullets = listOf(
                        "Create or pick a dedicated empty folder for your vault (e.g., /CipherSilo) so backups stay isolated."
                    )
                ),
                ProviderGuideCard(
                    title = "Choose Password or SSH Private Key",
                    bullets = listOf(
                        "Use Password login for quick setup, or an SSH Private Key (OpenSSH Ed25519 / RSA, recommended for VPS and NAS setups)."
                    )
                ),
                ProviderGuideCard(
                    title = "Verify & Trust the Server Fingerprint",
                    bullets = listOf(
                        "On first connection, verify and trust your server's SHA-256 SSH fingerprint to protect against tampering.",
                        "If the server's fingerprint ever changes later, CipherSilo blocks the connection automatically."
                    ),
                    warningNote = "Only tap Trust & Connect if the fingerprint matches your server (check with ssh-keygen -lf on the host)."
                ),
                ProviderGuideCard(
                    title = "Safe Disconnect Anytime",
                    bullets = listOf(
                        "Disconnecting removes local credentials, private keys, and the pinned fingerprint from your phone without deleting your encrypted server backups."
                    )
                )
            )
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
        guides.getValue(ProviderPreset.GCS),
        guides.getValue(ProviderPreset.WEBDAV),
        guides.getValue(ProviderPreset.SFTP),
        guides.getValue(ProviderPreset.CUSTOM_S3)
    )

    fun forPreset(preset: ProviderPreset): ProviderSetupGuide = guides.getValue(preset)
}
