# CipherSilo — Bring-Your-Own-Bucket Encrypted Android Backup Blueprint

**Status:** Locked Pre-Code Specification (v1.2)
**App Name:** CipherSilo
**Package ID / Application ID:** `com.calebms.ciphersilo`
**Web / Docs / Privacy Policy:** `https://ciphersilo.calebms.com` (Cloudflare Pages)
**License:** MIT
**Target Platform (v1):** Android — `minSdk = 28` (Android 9.0), Kotlin, Jetpack Compose, Material 3, WorkManager
**Future Platform (v2):** Desktop Client (Linux/Windows/macOS sharing the exact same bucket format)
**Initial Providers:** S3-Compatible APIs (Cloudflare R2, AWS S3, Backblaze B2, Custom S3 / MinIO)
**Distribution:** Dual-flavor build (`play` for Google Play, `foss` for GitHub Releases / F-Droid)
**Naming Check:** Clear across GitHub, Google Play, and Apple App Store at time of lock (still do a quick Play Console/trademark check before final store listing).

---

## 1. Locked Decisions Summary

| Decision | Locked Choice | Why It Matters |
| :--- | :--- | :--- |
| **App Name & Package** | **CipherSilo** / `com.calebms.ciphersilo` | Permanent once published on Google Play; reverse-domain matches `calebms.com`. |
| **Minimum Android SDK** | `minSdk = 28` (Android 9.0) | Clean Keystore/StrongBox/Biometric API baseline with minimal legacy shims. |
| **Encryption Chunk Size** | `4 MiB` ($4,194,304$ bytes) plaintext per chunk | Lower per-file overhead and fewer HTTP `Range` calls on modern 4 GB+ RAM phones. |
| **Recovery Key** | **24-word BIP39 mnemonic** | Paper-friendly recovery without forcing users to own a password manager. |
| **Account Passphrase Save** | Android **Autofill + Credential Manager** | Triggers Google Password Manager save/autofill automatically for the vault passphrase (with safe fallback on de-Googled devices). |
| **S3 Client Stack** | **Custom OkHttp + AWS SigV4 signer** | Tiny APK footprint, zero AWS SDK bloat, tight control over R2/B2/MinIO quirks. |
| **Web & Compliance Host** | **Cloudflare Pages** at `ciphersilo.calebms.com` | Hosts landing page, Play Store Privacy Policy URL, crypto spec docs, and `foss` APK release links. |
| **Dev & Agent Workflow** | Antigravity terminal + `gh` CLI + Git worktrees | Parallel Neon/Helium/Hydrogen execution; user reviews, runs on device, and reads Logcat in Android Studio. |

---

## 2. Vision & Non-Negotiable Principles

1. **Zero Developer Infrastructure:** CipherSilo runs no backend servers, no auth service, no telemetry endpoint, and no relay. Every byte flows strictly between the user's device and the user's storage bucket.
2. **True Client-Side Zero-Knowledge Encryption:** Neither the developer nor the storage provider (Cloudflare, AWS, Backblaze) can read file contents, filenames, folder names, or folder hierarchy.
3. **Cross-Platform Vault Portability:** Bucket layout, encryption framing, and metadata syncing are platform-agnostic so a future desktop client can mount, browse, upload, and restore from the exact same bucket with zero migration.
4. **Offline-First & Cost-Aware:** Local state prevents redundant `ListObjects` or `PutObject` calls that burn battery, mobile data, and Class A/B operations.
5. **Single Codebase, Dual Flavors:** Play Store policy restrictions never cripple the open-source GitHub release.

---

## 3. Key Architectural Decisions & Reality Checks

### 3.1 Do we need a database?
**Yes — a strictly local SQLite database (via Room), NOT a remote database.**
Without a local database, CipherSilo would have to re-download and decrypt bucket indexes on every screen load, re-hash thousands of photos on every scan, and lose in-progress uploads when Android kills background workers.
* **Role:** High-speed local cache, transfer queue, backup rule store, and Class A/B operation ledger.
* **Disaster recovery:** The encrypted vault metadata in the bucket is always the source of truth. Clearing app data or installing on a new phone rebuilds the local DB automatically.

### 3.2 Virtual Folders (Main + Create, Rename, Delete)
Object storage has no true directories and no atomic rename. Storing plaintext prefixes like `DCIM/photo.jpg` leaks metadata and forces expensive copy-and-delete loops on rename.
* Store encrypted file payloads once as opaque flat blobs under `blobs/<shard>/<blobId>.enc`.
* Represent `Main` and all user-created folders strictly inside the encrypted metadata index.
* **Rename folder:** $O(1)$ metadata edit — instant, zero blob re-uploads.
* **Delete folder:** Marks the folder and descendant records as deleted (tombstoned), then deletes any blobs no longer referenced anywhere in the vault. Always show a warning modal displaying exact item count and total size before confirming.

### 3.3 Analytics: Storage Used, Class A/B Ops, and Bandwidth
Pure S3 API keys cannot read provider billing dashboards or bucket-wide operation metrics. Solve with two tiers:
* **Tier 1 — Guaranteed Local Ledger (v1 built-in, S3-only, works on all providers):** Every HTTP call logs its operation class (`A`, `B`, or `FREE`) and uploaded/downloaded byte counts in Room. Total vault storage is computed directly from the manifest index. Label clearly as *"Tracked by this device"* (and optionally sum per-device usage summaries stored in `devices/<deviceId>.enc`).
* **Tier 2 — Optional Provider Analytics Add-on (Phase 2, opt-in):** Users can paste an optional read-only analytics token per provider (Cloudflare GraphQL Analytics API for R2, read-only CloudWatch IAM policy for S3, native reporting token for B2). Onboarding must **never** require Tier 2 tokens.

### 3.4 Lock-Free Multi-Device Sync (Backblaze B2 Safe)
Backblaze B2's S3-compatible API does **not** support conditional writes (`If-Match` / `If-None-Match` on `PutObject`).
* **Solution — Append-Only Per-Device Journals + Periodic Snapshots:**
  * Each install generates a UUID `deviceId` and writes *only* under `manifests/journals/<deviceId>/<zeroPaddedSeq>.enc`.
  * Zero shared-key writes = zero locks needed, zero race conditions, 100% compatible with R2, AWS S3, B2, and MinIO.
  * Deterministic replay: order mutations by timestamp with `deviceId` tie-breaker (Last-Write-Wins per entity ID; delete tombstones persist so deleted files do not resurrect).
  * **Compaction:** After a batch threshold (e.g., 50 uncompacted journal files), write a compacted `manifests/snapshots/<timestamp>-<deviceId>.enc` recording the latest applied sequence number per device.

---

## 4. Bucket Layout (Cross-Platform Vault Spec)

| Object Key Pattern | Encrypted With | Purpose |
| :--- | :--- | :--- |
| `vault.json` | Plaintext envelope metadata + wrapped Master Key | Vault detection flag, format version, cipher suite ID, Argon2id params, random salt, MK wrapped by Passphrase KEK, MK wrapped by Recovery Key KEK. |
| `blobs/<shard>/<blobId>.enc` | Per-file random DEK (wrapped inside metadata) | Immutable encrypted file content using `4 MiB` chunks. `<shard>` = first 2 hex chars of `blobId`. |
| `manifests/snapshots/<timestamp>-<deviceId>.enc` | Master Key | Compacted encrypted snapshot of folders, files, tombstones, and per-device sequence watermarks. |
| `manifests/journals/<deviceId>/<zeroPaddedSeq>.enc` | Master Key | Small append-only delta batch written exclusively by one device. |
| `devices/<deviceId>.enc` | Master Key | Lightweight encrypted device profile (friendly name, last sync time, app version, optional device op/bandwidth totals). |

`HEAD vault.json` is a single Class B call that cleanly distinguishes an empty bucket (new user) from an existing vault (returning user / new device).

---

## 5. Cryptography, Key Management & Android Password Saving

Use **Libsodium** (via Lazysodium on Android, natively portable to Rust/Go/C++/Node for the future desktop client). Never roll custom cryptographic primitives.

### 5.1 Key Hierarchy (Envelope Encryption)
1. **Master Key (MK):** Random $256$-bit key created locally at vault initialization.
2. **Passphrase KEK:** Derived from passphrase + random salt in `vault.json` via **Argon2id** (tuned to unlock in ~0.5–1.5s on mid-range Android RAM without OOM; exact parameters stored in `vault.json` for desktop parity).
3. **Recovery Key KEK:** Derived from a generated **24-word BIP39 mnemonic** (checksummed, standard English wordlist). Wraps a second independent copy of the MK in `vault.json`.
   * *Passphrase rotation* only re-wraps MK in `vault.json` — zero blobs are re-encrypted or re-uploaded.
4. **Per-File DEK:** Fresh random $256$-bit key per uploaded blob, stored encrypted inside the file's manifest record (wrapped with MK).

### 5.2 Streaming `4 MiB` Chunk Framing & Multipart Math
* **Cipher:** **XChaCha20-Poly1305** (fast in software on budget ARM CPUs, extended 192-bit nonces, authenticated).
* **Plaintext Chunk Size:** `4 MiB` ($4,194,304$ bytes).
* **On-Wire Chunk Overhead:** Each chunk carries a small header + 16-byte Poly1305 authentication tag (exact byte layout frozen in `CRYPTO.md` during M0).
* **Integrity Binding:** Associated Data (AD) binds `(blobId, chunkIndex, isFinalChunk)`. Nonce is deterministically derived from `chunkIndex` under the unique per-file DEK. Prevents reordering, cross-file chunk swapping, and silent truncation.
* **Single-Pass Content Hash:** Compute **BLAKE3** (or SHA-256) of plaintext bytes during the exact same read pass that encrypts the file. Store inside encrypted metadata for duplicate detection and fast local-file matching.
* **Critical S3 Multipart Rule (`EntityTooSmall` prevention):** S3/R2/B2 require every multipart upload part (except the last) to be **at least `5 MiB`**. Since one encrypted `4 MiB` chunk is slightly under `5 MiB`, the streaming uploader **must buffer/aggregate 2 encrypted chunks (~`8 MiB`) per multipart part** (or use single `PUT` for files under `8 MiB`). Peak streaming memory stays comfortably under `32 MiB` on a 4 GB RAM device.

### 5.3 Android Credential Manager & Password Manager Integration
To let users save their **Vault Passphrase** directly to their Google account (or any installed password manager) without requiring a third-party app:
* **Compose Autofill (Creation & Unlock screens):**
  * Apply `Modifier.semantics { contentType = ContentType.NewPassword }` on the passphrase creation `TextField` (and `ContentType.Password` on unlock).
  * Use a deterministic identifier field (`ContentType.NewUsername` / hidden or visible label formatted like `ciphersilo:<bucketName>`) so users with multiple buckets do not overwrite each other's saved passphrase.
  * Call `LocalAutofillManager.current?.commit()` when the user submits vault creation (and `cancel()` on abort).
* **Explicit Save Prompt via `androidx.credentials` (`CredentialManager`):**
  * Immediately after `vault.json` initializes successfully, invoke `CreatePasswordRequest(id = "ciphersilo:<bucketName>", password = passphrase)` using an `Activity` context so Android displays the native Google Password Manager bottom sheet ("Save password?").
  * On the unlock screen, offer a subtle "Use saved passphrase" trigger via `GetCredentialRequest(listOf(GetPasswordOption()))`.
  * **De-Googled / `foss` safety:** Catch `CreateCredentialUnsupportedException`, `CreateCredentialCancellationException`, and `NoCredentialException` silently and gracefully — never block vault setup if Credential Manager or Play Services is unavailable.
* **Zero-Knowledge Security Guidance for the 24-Word Recovery Key:**
  * Offer Credential Manager save strictly for the **Vault Passphrase**.
  * Do **not** auto-prompt saving the **24-word BIP39 Recovery Key** to the same Google account — advise users to write it on paper or store it offline separately so a single compromised Google account cannot compromise both recovery factors (still allow explicit manual Copy if the user chooses).

### 5.4 Local Device Key & Credential Storage
* Store S3 API credentials and cached unwrapped MK inside preferences encrypted by a hardware-backed **Android Keystore** AES-256-GCM key (StrongBox where supported, TEE fallback).
* Optional **BiometricPrompt** gating for app/session unlock.
* Disable Android cloud Auto Backup (`android:allowBackup="false"` and explicit `data_extraction_rules.xml` exclusions) so Android never backs up API keys or cached vault keys unencrypted to Google Drive.
* Never log passphrases, keys, authorization headers, or decrypted filenames.

---

## 6. Custom OkHttp + AWS SigV4 Storage Layer

Building directly on OkHttp keeps APK size small and gives full control over S3-compatible provider quirks.

### 6.1 SigV4 Signer Requirements (Pure Kotlin, Zero Android Deps)
* Implements **AWS Signature Version 4 (`AWS4-HMAC-SHA256`)** with full canonical URI encoding (RFC 3986, preserving `/` in object keys), sorted query parameters, sorted lowercase canonical headers, and ISO-8601 UTC signing timestamps.
* **Mandatory Unit Tests:** Validate signer output byte-for-byte against official AWS SigV4 test vectors.
* **Streaming & Payload Hashing:**
  * Use `x-amz-content-sha256: UNSIGNED-PAYLOAD` over HTTPS for `GET`, `HEAD`, single-part `PUT`, and `UploadPart` streaming calls (avoids double-reading large video streams into RAM or temp files).
  * Compute real SHA-256 hex for tiny XML control calls (`CompleteMultipartUpload`, `DeleteObjects`).
* **Header Quirks (Critical for R2 & Backblaze B2):**
  * Leave the `Range` header **unsigned** (per AWS SigV4 best practice and B2 compatibility).
  * Send `Accept-Encoding: identity` on ranged `GET` requests to prevent transparent compression from breaking byte offsets.
  * Send `Content-MD5` (Base64) on batch `DeleteObjects` POST XML requests (required by AWS S3 and several S3-compatible servers; fall back to individual `DELETE` if a custom server rejects batch deletes).
  * **NEVER** send `If-Match` or `If-None-Match` on default writes (breaks Backblaze B2).
* **Interceptor for Tier 1 Usage Ledger:** An OkHttp interceptor/listener automatically records op type/class and exact bytes sent/received per request — guaranteeing 100% accurate local analytics without manual bookkeeping across repositories.
* **Clock Skew Recovery:** Parse HTTP `403 RequestTimeTooSkewed` responses and surface a clear *"Check your phone's automatic date & time setting"* message.

### 6.2 v1 S3-Compatible Provider Presets

| Preset | Endpoint Template | Region | Addressing Style | Notes |
| :--- | :--- | :--- | :--- | :--- |
| **Cloudflare R2** | `https://<accountId>.r2.cloudflarestorage.com` | `auto` | Path-style | Free egress; great default recommendation. |
| **AWS S3** | Regional endpoint | User selected (e.g., `eu-west-1`) | Virtual-hosted | Guide user to least-privilege IAM policy scoped to bucket ARN. |
| **Backblaze B2** | `https://s3.<region>.backblazeb2.com` | Derived from endpoint | Virtual-hosted / Path | Works seamlessly because journal design uses zero conditional writes. |
| **Custom S3 / MinIO** | User entered URL | User entered / `us-east-1` | Toggle (Path vs Virtual) | Powers both self-hosters and local Docker MinIO agent tests. |

---

## 7. Local Database Schema (Room / SQLite)

| Table | Key Fields | Responsibility |
| :--- | :--- | :--- |
| `folders` | `folderId`, `parentId`, `name`, `isMainRoot`, `createdAt`, `updatedAt`, `isDeleted`, `modifiedByDeviceId` | Virtual folder hierarchy (`Main` root pre-created at init). |
| `files` | `fileId`, `folderId`, `blobId`, `encryptedDek`, `displayName`, `mimeType`, `plainSizeBytes`, `encryptedSizeBytes`, `chunkSize`, `contentHash`, `originalCreatedAt`, `updatedAt`, `isDeleted`, `localUri`, `localPresenceState`, `localLastCheckedAt` | Vault file metadata + local match status (`LOCAL_AND_BACKED_UP`, `CLOUD_ONLY`, `PENDING_UPLOAD`, `CONFLICT`). |
| `backup_rules` | `ruleId`, `sourceType` (`MEDIASTORE_BUCKET` / `SAF_TREE` / `FS_PATH`), `sourceIdentifier`, `sourceLabel`, `targetFolderId`, `enabled`, `includeVideos`, `createdAt`, `lastScanCursor` | Folder backup mappings (default: `DCIM/Camera` -> `Main`). |
| `transfer_queue` | `taskId`, `direction`, `fileId`, `localUri`, `targetFolderId`, `status`, `bytesTransferred`, `totalBytes`, `retryCount`, `s3MultipartUploadId`, `partCheckpoints`, `lastError`, `createdAt` | Process-death-safe queue supporting resumable ~`8 MiB` multipart uploads. |
| `usage_ledger` | `eventId`, `timestamp`, `opType`, `opClass` (`A`/`B`/`FREE`), `bytesUp`, `bytesDown`, `sourceTag` | Guaranteed Tier 1 local ops & bandwidth history. |
| `pending_journal_ops` | `opId`, `entityType`, `entityId`, `payloadJson`, `createdAt` | Outbox batched into a single journal file per sync cycle. |
| `sync_watermarks` | `deviceId`, `lastAppliedSeq`, `lastSnapshotId`, `lastSyncedAt` | Tracks merged remote journal progress per device. |

---

## 8. Complete User Flows & Screen Map

### Flow A: First Launch & Provider Setup
1. **Welcome:** Zero-server encrypted backup pitch, link to `https://ciphersilo.calebms.com` & Privacy Policy, "Get Started".
2. **Choose Provider:** Cloudflare R2, AWS S3, Backblaze B2, Custom S3.
3. **Guided Instructions Stepper:** 4 concise steps for the selected provider (create **private** bucket, create **bucket-scoped** keys, copy endpoint/bucket/region, Keystore security reassurance).
4. **Credentials & Connection Test:** `ListObjectsV2(maxKeys=1)` + `HEAD vault.json` with human-readable error mapping.

### Flow B: New User vs Returning User / New Device Gate
* **`vault.json` NOT found (New User):**
  1. Create Vault Passphrase (strength meter + `ContentType.NewPassword` autofill + warning).
  2. Display **24-word BIP39 Recovery Key** + lightweight 3-word verification check (warn against saving recovery phrase alongside passphrase).
  3. Initialize vault -> upload `vault.json`, create `Main` root folder, write initial device profile/journal -> trigger Credential Manager `CreatePasswordRequest` for the **passphrase only**.
  4. Default Backup Rules: pre-select `DCIM/Camera` -> `Main` (Screenshots off by default; add/remove folders freely).
  5. Sync & Network defaults: Wi-Fi only (default) vs Wi-Fi + Mobile data; automatic periodic interval or Manual only.
  6. Optional Biometric Lock prompt -> Enter Dashboard.
* **`vault.json` FOUND (Returning User / New Device):**
  1. Show *"Existing Vault Detected"* (never allow silently overwriting `vault.json`).
  2. Unlock with Passphrase (Credential Manager autofill button available) OR *"Use 24-word Recovery Key"*.
  3. Derive KEK -> unwrap MK -> download latest snapshot + newer journals -> hydrate Room DB.
  4. Local Reconciliation Pass: scan media permissions, match existing local photos by content hash/size+date, mark as `Local & Backed Up` (prevents duplicate re-uploads).
  5. Ask explicitly before enabling auto-backup rules on the new device -> Enter Dashboard.

### Flow C: Main 4-Tab Experience
1. **Dashboard:** Sync hero status + prominent **"Sync Now"** button, Usage Card (Total Vault Storage, Class A Ops, Class B Ops, Up/Down Bytes with timeframe filter), active transfer queue controls, **"Manually Back Up Files"** action.
2. **Vault:** Starts at `Main`; grid/list toggle; Create/Rename/Delete folder (with item count + size warning modal) + Download Folder; smart item state (`Local & Backed Up` hides Download and offers `Open Local`; `Cloud Only` shows prominent Download button); multi-select move/download/delete.
3. **Backup Rules:** Toggle `DCIM/Camera` and any added sources, remap target vault folder per rule, toggle videos/screenshots, `play` (`MediaStore` + SAF subfolders) vs `foss` (adds optional `MANAGE_EXTERNAL_STORAGE` for root `Downloads/`).
4. **Settings:** Network/charging/interval rules, Security (change passphrase via `vault.json` re-wrap, view Recovery Key behind re-auth, Biometric toggle, Lock Now), Provider details + optional Tier 2 Analytics token, Connected Devices list, Diagnostics (redacted local logs, Rebuild Local Index from Bucket, Export Usage Report).

### Flow D: Background Sync Engine (`WorkManager`)
1. Pre-flight guards (unlocked MK present, Wi-Fi/charging constraints, disk buffer headroom, mutex preventing parallel sync workers).
2. **Pull first:** Discover & merge newer snapshots/journals from other devices.
3. **Scan local:** Incremental `MediaStore` (`DATE_MODIFIED` cursor + `RELATIVE_PATH`) / SAF / FS scan. Local deletions **never** delete cloud backups.
4. **Dedup & enqueue:** Match local metadata -> hash candidates -> mark existing matches as `LOCAL_AND_BACKED_UP` -> enqueue new uploads.
5. **Stream & upload:** Single-pass hash + `4 MiB` XChaCha20-Poly1305 chunks -> single `PUT` (< `8 MiB`) or resumable multipart (~`8 MiB` parts, checkpointing ETags per part).
6. **Batch journal flush:** Flush all `pending_journal_ops` once per cycle to `manifests/journals/<deviceId>/<nextSeq>.enc`; trigger snapshot compaction when threshold reached.
7. Foreground notification with live progress + Pause/Cancel action.

---

## 9. Dual Flavors (`play` vs `foss`) & Cloudflare Pages Site (`ciphersilo.calebms.com`)

### 9.1 Gradle Product Flavors
| Aspect | `play` Flavor (Google Play) | `foss` Flavor (GitHub Releases / F-Droid) |
| :--- | :--- | :--- |
| **Media Access** | `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO` (`MediaStore` folder filter) | Same + optional `MANAGE_EXTERNAL_STORAGE` |
| **`Downloads/` Root Backup** | Subfolders via SAF (`ACTION_OPEN_DOCUMENT_TREE`) | Seamless root `Downloads/` & custom directories |
| **Update Checker** | Excluded (Play policy) | Optional GitHub Releases API check |
| **Artifact Signing** | Play App Signing | GitHub Actions CI signed APK + SHA-256 checksums |

### 9.2 Static Site (`site/` folder -> Cloudflare Pages at `ciphersilo.calebms.com`)
Keep the static website in a clean `site/` directory inside the repo (deployed automatically by Cloudflare Pages on pushes to `main` — zero maintenance):
* `/` — Minimal landing page (features, zero-server architecture diagram, links to GitHub, Google Play, and latest `foss` APK).
* `/privacy` — Exact Privacy Policy URL required by Google Play Console (explicit zero developer servers, zero analytics, user-selected bucket endpoints).
* `/crypto` — Readable summary of `CRYPTO.md` and threat model for security reviewers.
* `/setup` — Quick visual setup guides for Cloudflare R2, AWS S3, and Backblaze B2 (can also be deep-linked from the app).

---

## 10. Multi-Module Layout & Antigravity Ownership

```
ciphersilo/
├── app/                     # Neon integrates: nav graph, DI, play/foss flavors, theme, notifications
├── core/
│   ├── model/               # Neon locks first: immutable domain models, enums, errors, contracts
│   ├── crypto/              # Helium: Libsodium, Argon2id, BIP39, 4 MiB XChaCha20-Poly1305, BLAKE3
│   ├── storage/             # Helium: StorageProvider, OkHttp + SigV4 signer, multipart, usage interceptor
│   ├── database/            # Helium: Room DB, DAOs, migrations, Keystore encrypted prefs
│   └── sync/                # Helium: Journal merger, snapshots, MediaStore/SAF/FS scanner, WorkManager
├── feature/
│   ├── onboarding/          # Hydrogen: Provider picker, checklists, connection test, vault gate, CredMan
│   ├── dashboard/           # Hydrogen: Hero status, Tier 1 usage cards, transfer queue, manual upload
│   ├── vault/               # Hydrogen: Virtual folder browser, CRUD, smart badges, download/export
│   └── rules/               # Hydrogen: Backup rules editor, flavor permissions UX, Settings screens
├── site/                    # Static Cloudflare Pages site -> ciphersilo.calebms.com
├── docs/
│   ├── BLUEPRINT.md         # This specification
│   ├── CRYPTO.md            # Wire-level binary framing & threat model (frozen in M0)
│   └── AGENT_PLAYBOOK.md    # Antigravity + gh + Git worktree workflow
└── .github/workflows/       # CI: unit/MinIO tests, dual-flavor builds, tagged signed releases
```

---

## 11. Sequential Milestones & Exit Criteria

| Milestone | Scope | Exit Gate |
| :--- | :--- | :--- |
| **M0: Repo, Spec & Scaffold** | `gh` public repo, MIT `LICENSE`, `CRYPTO.md`, multi-module Gradle (`minSdk = 28`, `com.calebms.ciphersilo`), `play`/`foss` flavors, `:core:model`, CI workflow. | Both flavors assemble cleanly via `./gradlew`; Neon approves all module interfaces. |
| **M1: Crypto Engine** | Envelope encryption, Argon2id, 24-word BIP39, `4 MiB` chunked XChaCha20-Poly1305, single-pass hash. | JVM tests pass: round-trip, single-chunk seek decrypt, tamper/truncation rejection, wrong passphrase, passphrase rotation without blob re-encryption, peak RAM bounded. |
| **M2: OkHttp + SigV4 Storage** | SigV4 signer (AWS test vectors), R2/S3/B2/Custom presets, ~`8 MiB` multipart resume, `Range` GET, batch delete w/ `Content-MD5` + fallback, usage interceptor. | Integration tests pass against local **MinIO** container; asserts zero `If-Match`/`If-None-Match` headers and unsigned `Range`. |
| **M3: Room DB & Journal Sync** | Room schema, Keystore prefs, append-only per-device journals, LWW tombstones, snapshot compaction, `usage_ledger`. | Dual-device concurrency test (Device A + Device B editing/renaming/deleting/uploading) converges identically with zero lost data. |
| **M4: Onboarding & Vault Gate** | Provider checklists, probe, `HEAD vault.json` branching, Credential Manager passphrase save/get, BIP39 verification. | Emulator test against MinIO: init vault -> wipe app data -> reconnect -> unlock via passphrase AND via 24-word recovery key -> full restore. |
| **M5: Auto-Backup Engine** | `MediaStore` delta scan, `DCIM/Camera` default, Wi-Fi/charging rules, `WorkManager` queue, journal batching. | Emulator test: kill process mid-multipart upload -> resumes safely; delete local photo -> cloud copy remains; `usage_ledger` matches MinIO logs. |
| **M6: Vault Browser & Settings** | Virtual folders CRUD (`Main`, rename, delete w/ warning), `Local & Backed Up` vs `Cloud Only` UX, download/export, manual upload, Settings & repair tool. | Zero plaintext filenames visible in MinIO; rename triggers zero blob re-uploads; local items hide Download; cloud items decrypt bit-identically. |
| **M7: Site & Dual-Flavor Release** | `site/` deployed to `ciphersilo.calebms.com`, `foss` `MANAGE_EXTERNAL_STORAGE`, GitHub Actions signed release APKs + SHA-256, Play Store checklist. | Live `/privacy` URL, verified signed APKs on GitHub Releases, Play Console prep complete. |