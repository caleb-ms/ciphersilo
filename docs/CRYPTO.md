# CipherSilo Cryptographic Specification (`CRYPTO.md`)

**Format Version:** `1`  
**Cipher Suite ID:** `xchacha20poly1305-argon2id-blake3-v1`  
**Status:** Frozen in Milestone M0  
**Cross-Platform Target:** Android v1 (`com.calebms.ciphersilo`) & Desktop v2 (shared bucket format)

All multi-byte integer fields in binary headers, nonces, and associated data are **big-endian (network byte order)**. All Base64 strings use **standard Base64 without line wraps (RFC 4648 Section 4)** unless noted otherwise.

---

## 1. Cryptographic Primitives & Frozen Constants

All primitives must be implemented using **Libsodium** (Lazysodium on Android, standard `libsodium` bindings on Desktop) and standard SHA-256 / HKDF-SHA256 / BLAKE3 libraries. Never roll custom primitives.

| Constant | Value | Notes |
| :--- | :--- | :--- |
| `VAULT_FORMAT_VERSION` | `1` (`0x01`) | Stored in `vault.json` and binary headers |
| `CIPHER_SUITE_ID` | `"xchacha20poly1305-argon2id-blake3-v1"` | String ID in `vault.json` |
| `CIPHER_SUITE_BYTE` | `0x01` | Binary ID in `CSL1` header |
| `AEAD` | `XChaCha20-Poly1305-IETF` | `crypto_aead_xchacha20poly1305_ietf_*` |
| `KEY_SIZE_BYTES` | `32` (256 bits) | MK, KEKs, and per-file DEKs |
| `NONCE_SIZE_BYTES` | `24` (192 bits) | Extended nonce for XChaCha20 |
| `POLY1305_TAG_SIZE_BYTES` | `16` (128 bits) | Authentication tag per chunk / envelope |
| `BLOB_ID_SIZE_BYTES` | `16` (128 bits) | 32 lowercase hex chars in object keys |
| `PLAINTEXT_CHUNK_SIZE_BYTES` | `4,194,304` (`4 MiB` / `0x00400000`) | Plaintext bytes per non-final chunk |
| `ENCRYPTED_CHUNK_STRIDE_BYTES` | `4,194,320` (`4 MiB + 16 B`) | Ciphertext + tag per non-final chunk |
| `BLOB_HEADER_SIZE_BYTES` | `32` | Fixed header size for `CSL1` blobs |
| `SINGLE_PUT_MAX_ENCRYPTED_BYTES` | `8,388,672` (`32 + 2 * 4,194,320`) | Up to 2 full encrypted chunks use single `PUT` |
| `S3_MULTIPART_MIN_PART_BYTES` | `5,242,880` (`5 MiB`) | S3/R2/B2 minimum for non-final multipart parts |
| `ARGON2_ALGORITHM` | `argon2id13` | `crypto_pwhash_ALG_ARGON2ID13` |
| `ARGON2_OPS_LIMIT` | `3` | Time cost (`iterations`) |
| `ARGON2_MEM_LIMIT_BYTES` | `67,108,864` (`64 MiB`) | Tuned for mid-range Android RAM without OOM |
| `ARGON2_PARALLELISM` | `1` | Libsodium `crypto_pwhash` standard |
| `ARGON2_SALT_SIZE_BYTES` | `16` | CSPRNG salt per vault / per rotation |
| `BIP39_WORD_COUNT` | `24` | English wordlist (256-bit entropy + 8-bit SHA-256 checksum) |
| `CONTENT_HASH` | `BLAKE3-256` | 32-byte digest, stored as 64 lowercase hex chars |

---

## 2. Key Hierarchy (Envelope Encryption)

1. **Master Key (MK):** 32 random bytes generated locally via CSPRNG (`randombytes_buf`) at vault initialization. Never stored in plaintext in the bucket.
2. **Passphrase KEK:** Derived from the UTF-8 normalized passphrase (NFC) and `kdf.saltBase64` (16 bytes) using **Argon2id**:
   ```text
   passphraseKek = Argon2id(
       password = UTF8(passphrase),
       salt     = passSalt16Bytes,
       opsLimit = kdf.opsLimit,          // default 3
       memLimit = kdf.memLimitBytes,     // default 67108864 (64 MiB)
       parallel = kdf.parallelism,       // default 1
       outLen   = 32
   )
   ```
   Exact KDF parameters are stored in `vault.json` so future desktop clients and older vaults unlock deterministically.
3. **Recovery Key KEK:** Generated from 256 bits of CSPRNG entropy encoded as a **24-word BIP39 English mnemonic** (standard 8-bit SHA-256 checksum). On recovery, validate checksum and decode back to the raw 32-byte entropy:
   ```text
   recoveryKek = HKDF-SHA256(
       ikm    = bip39Entropy32Bytes,
       salt   = recoverySalt16Bytes,
       info   = UTF8("ciphersilo:v1:recovery-kek:" + vaultId),
       length = 32
   )
   ```
4. **Per-File Data Encryption Key (DEK):** Fresh 32 random bytes generated per uploaded blob. Stored exclusively wrapped with MK inside the encrypted manifest/journal record (never stored in plaintext or inside the blob header).

---

## 3. `vault.json` Schema

Object key: `vault.json` (at bucket root).  
A single `HEAD vault.json` (Class B) distinguishes an empty bucket (new vault) from an existing vault (unlock / new device). Clients **must never** silently overwrite an existing `vault.json`.

```json
{
  "version": 1,
  "vaultId": "550e8400-e29b-41d4-a716-446655440000",
  "cipherSuite": "xchacha20poly1305-argon2id-blake3-v1",
  "chunkSizeBytes": 4194304,
  "createdAtEpochMs": 1797838800000,
  "kdf": {
    "algorithm": "argon2id13",
    "opsLimit": 3,
    "memLimitBytes": 67108864,
    "parallelism": 1,
    "saltBase64": "<16 random bytes, Base64>"
  },
  "passphraseWrap": {
    "nonceBase64": "<24 random bytes, Base64>",
    "ciphertextBase64": "<32-byte MK + 16-byte tag = 48 bytes, Base64>"
  },
  "recoveryWrap": {
    "kdf": "hkdf-sha256-bip39-entropy-v1",
    "saltBase64": "<16 random bytes, Base64>",
    "nonceBase64": "<24 random bytes, Base64>",
    "ciphertextBase64": "<32-byte MK + 16-byte tag = 48 bytes, Base64>"
  }
}
```

### Associated Data (AD) for Key Wrapping

| Wrap Target | Associated Data (exact UTF-8 bytes) |
| :--- | :--- |
| `passphraseWrap` | `"ciphersilo:v1:mk-wrap:passphrase:" + vaultId` |
| `recoveryWrap` | `"ciphersilo:v1:mk-wrap:recovery:" + vaultId` |

Binding `vaultId` prevents swapping a wrapped key block from one vault into another.

### Passphrase Rotation

Rotating the vault passphrase requires **zero blob re-encryption or re-upload**:
1. Unlock the existing `MK` (using current passphrase or 24-word recovery key).
2. Generate a fresh 16-byte `salt` and fresh 24-byte `nonce`.
3. Derive the new `passphraseKek` using Argon2id and re-wrap the exact same `MK` with AD `"ciphersilo:v1:mk-wrap:passphrase:" + vaultId`.
4. Replace `kdf` and `passphraseWrap` in `vault.json`, keeping `vaultId`, `createdAtEpochMs`, and `recoveryWrap` unchanged.
5. Upload updated `vault.json` (no conditional write headers — keep Backblaze B2 compatibility).

---

## 4. Encrypted Blob Binary Framing (`blobs/<shard>/<blobId>.enc`)

* **`blobId`:** 16 random bytes encoded as 32 lowercase hex characters (`[0-9a-f]{32}`).
* **`<shard>`:** First 2 lowercase hex characters of `blobId` (256 shard buckets).
* **Opaque Keys Only:** Never include plaintext filenames, folder names, extensions, or MIME types in any S3 object key.

### 4.1 32-Byte File Header

| Byte Offset | Length | Field | Value / Encoding |
| :---: | :---: | :--- | :--- |
| `0..3` | 4 | Magic | `0x43 0x53 0x4C 0x31` (ASCII `"CSL1"`) |
| `4` | 1 | Format Version | `0x01` |
| `5` | 1 | Cipher Suite ID | `0x01` (`xchacha20poly1305-argon2id-blake3-v1`) |
| `6..9` | 4 | Chunk Size (bytes) | `uint32_be` (`0x00400000` = `4,194,304`) |
| `10..25` | 16 | `blobId` (raw) | Raw 16 bytes corresponding to `<blobId>` hex |
| `26..31` | 6 | Reserved Flags | Must be all `0x00`; decoders **must reject** non-zero bytes |

### 4.2 Chunk Stream (Offset `32..EOF`)

Plaintext is read sequentially in blocks of `4,194,304` bytes (`chunkIndex = 0, 1, 2, ...`):

* **Deterministic Nonce (24 bytes):**
  ```text
  nonce = blobId[0..15] || uint64_be(chunkIndex)
  ```
  Each blob uses a fresh random 256-bit DEK and a unique 128-bit `blobId`, and `chunkIndex` increments monotonically from `0`. Nonce reuse is strictly impossible.
* **Associated Data (41 bytes):**
  ```text
  AD = header[0..31] || uint64_be(chunkIndex) || isFinalByte
  ```
  where `isFinalByte` is `0x00` for every non-final chunk and `0x01` for the final chunk.
  This binds the entire header (magic, version, cipher suite, chunk size, `blobId`, reserved flags), chunk position, and end-of-file marker — preventing reordering, cross-file chunk swapping, header tampering, and silent truncation.
* **Chunk Sizes:**
  * Every **non-final** chunk encrypts exactly `4,194,304` plaintext bytes → `4,194,320` ciphertext+tag bytes (`ENCRYPTED_CHUNK_STRIDE_BYTES`).
  * The **final** chunk encrypts `1..4,194,304` plaintext bytes → `(finalPlainLen + 16)` ciphertext+tag bytes.
  * **Zero-byte file edge case:** Produces exactly 1 chunk at `chunkIndex = 0` with `isFinalByte = 0x01` and empty plaintext (`0` bytes) → `32 (header) + 16 (tag) = 48` total encrypted bytes.
* **Decoder Verification Rules:**
  1. Validate exact `header[0..3]` == `"CSL1"`, version == `0x01`, cipher suite == `0x01`, `chunkSizeBytes == 4,194,304`, header `blobId` matches expected `blobId`, and reserved bytes `26..31` are all `0x00`.
  2. Decrypt every chunk strictly with `isFinalByte = 0x00` until the final chunk, which must authenticate with `isFinalByte = 0x01`.
  3. Reject any trailing bytes after the final chunk authenticated with `isFinalByte = 0x01`.
  4. Reject streams that reach EOF without encountering a chunk authenticated with `isFinalByte = 0x01` (truncation detection).

### 4.3 Random-Access Chunk Seeking (HTTP `Range`)

Given `totalEncryptedSize` from object metadata and a 0-based `chunkIndex = i`:

```text
start        = 32 + i * 4_194_320
endInclusive = min(start + 4_194_320 - 1, totalEncryptedSize - 1)
isFinal      = (endInclusive == totalEncryptedSize - 1)
```

Send `Range: bytes=<start>-<endInclusive>` **unsigned** in SigV4, together with `Accept-Encoding: identity` so proxies never compress ranged bytes.

### 4.4 Single-Pass Content Hash (BLAKE3)

Compute `BLAKE3-256` over the plaintext stream during the exact same read pass that encrypts chunks. Do **not** read large media files twice and do **not** buffer whole files in memory. Store the digest as 64 lowercase hex characters in the encrypted file metadata record for deduplication and local reconciliation.

---

## 5. S3 Multipart Upload Aggregation (`~8 MiB` Parts)

S3, Cloudflare R2, and Backblaze B2 reject non-final multipart upload parts smaller than **`5 MiB` (`5,242,880` bytes)** with `EntityTooSmall`. A single encrypted `4 MiB` chunk (`4,194,320` bytes) is below `5 MiB`.

Therefore, the streaming uploader aggregates **2 encrypted chunks per multipart part**:

| Condition | Upload Strategy | Part Sizes |
| :--- | :--- | :--- |
| `totalEncryptedSize <= 8,388,672` (`<= 2` chunks, i.e., plaintext `<= 8 MiB`) | Single `PUT` | `48 .. 8,388,672` bytes |
| `totalEncryptedSize > 8,388,672` (`> 2` chunks) | Multipart Upload | Part 1: `header (32 B) + chunk 0 + chunk 1 = 8,388,672 B` (`~8 MiB` ≥ `5 MiB`).<br>Intermediate parts: 2 encrypted chunks = `8,388,640 B` (`~8 MiB` ≥ `5 MiB`).<br>Final part: remaining 1 or 2 chunks (`17 .. 8,388,640 B`; final part is exempt from `5 MiB` min). |

* **Peak streaming memory:** Buffering one ~`8 MiB` part plus one `4 MiB` plaintext chunk stays comfortably under `32 MiB` RAM even on 4 GB devices.
* **No conditional writes:** Never send `If-Match` or `If-None-Match` headers on `PUT` or multipart uploads (breaks Backblaze B2).
* **Checkpointing:** Persist `(s3MultipartUploadId, partNumber -> etag)` in the local `transfer_queue` table after each completed part so killed background workers resume without re-uploading finished parts.

---

## 6. Encrypted Manifest, Journal & Device Record Envelope

Applies to:
* `manifests/snapshots/<timestamp>-<deviceId>.enc` (`RecordType = 0x01`)
* `manifests/journals/<deviceId>/<zeroPaddedSeq>.enc` (`RecordType = 0x02`)
* `devices/<deviceId>.enc` (`RecordType = 0x03`)

All three record types are encrypted directly with the **Master Key (MK)**.

### 6.1 31-Byte Envelope Header

| Byte Offset | Length | Field | Value / Encoding |
| :---: | :---: | :--- | :--- |
| `0..3` | 4 | Magic | `0x43 0x53 0x4D 0x31` (ASCII `"CSM1"`) |
| `4` | 1 | Format Version | `0x01` |
| `5` | 1 | Record Type | `0x01` Snapshot, `0x02` Journal, `0x03` DeviceProfile |
| `6` | 1 | Compression | `0x00` None (raw UTF-8 JSON), `0x01` GZIP UTF-8 JSON |
| `7..30` | 24 | Nonce | Fresh 24-byte CSPRNG nonce |

* **Ciphertext + Tag (Offset `31..EOF`):**
  `XChaCha20-Poly1305-IETF(key = MK, nonce = header[7..30], plaintext = payloadBytes, ad = header[0..6] || UTF8(objectKey))`
* **Cross-Key Substitution Protection:** Binding the exact S3 `objectKey` (e.g. `manifests/journals/<deviceId>/000000000042.enc`) in AD prevents an attacker from replaying or relocating a valid encrypted journal/snapshot under another device's path or sequence number.
* **Lock-Free Per-Device Journals:** Each device writes exclusively under its own `<deviceId>/` prefix and batches all mutations from a sync cycle into one journal object (never one journal object per file).

### 6.2 Per-File DEK Wrapping Inside Manifest JSON

Inside encrypted snapshot/journal JSON records, each file's `encryptedDekBase64` encodes exactly **72 raw bytes** (`24-byte nonce || 32-byte ciphertext || 16-byte tag`):

```text
wrappedDek = nonce24 || XChaCha20-Poly1305-IETF(
    key       = MK,
    nonce     = nonce24,
    plaintext = dek32,
    ad        = UTF8("ciphersilo:v1:dek:" + fileId + ":" + blobId)
)
```

Binding both `fileId` and `blobId` prevents a tampered manifest from swapping DEKs between records.

### 6.3 Encrypted Cloud Thumbnail Object Spec (`thumbs/<shard>/<blobId>.enc`)

* **Object key:** `thumbs/<shard>/<blobId>.enc`, where `<shard>` is the first 2 lowercase hex characters of `blobId` (matching `blobs/`).
* **Plaintext format:** WebP image scaled proportionally to a maximum edge of `256 px`, quality `~75` (target `~10–30 KiB`).
* **Independent key derivation (zero nonce reuse with blob chunks):**
  ```text
  thumbKey = HKDF-SHA256(
      ikm    = fileDek,
      salt   = empty (32 zero bytes per RFC 5869),
      info   = UTF8("ciphersilo-thumb-v1"),
      length = 32
  )
  ```
* **30-Byte Binary Header (`CST1`):**

| Byte Offset | Length | Field | Value / Encoding |
| :---: | :---: | :--- | :--- |
| `0..3` | 4 | Magic | `0x43 0x53 0x54 0x31` (ASCII `"CST1"`) |
| `4` | 1 | Format Version | `0x01` |
| `5` | 1 | Cipher Suite ID | `0x01` (`xchacha20poly1305-argon2id-blake3-v1`) |
| `6..29` | 24 | Nonce | Fresh random 24-byte CSPRNG nonce |

* **Ciphertext + Tag (Offset `30..EOF`):**
  ```text
  XChaCha20-Poly1305-IETF(
      key       = thumbKey,
      nonce     = header[6..29],
      plaintext = webpBytes,
      ad        = UTF8("ciphersilo:v1:thumb:" + blobId)
  )
  ```
* **Backward compatibility:** Thumbnails are strictly optional. Older vaults and files with `hasThumbnail == false` (or missing `hasThumbnail` in v1 journals/snapshots) continue to load, stream, and decrypt identically.
* **Garbage collection:** When an unreferenced blob is permanently deleted from the vault, clients also issue `DELETE thumbs/<shard>/<blobId>.enc` (ignoring `404` / `NoSuchKey`).

---

## 7. Local Device Key Storage & Credential Manager Safety

1. **Android Keystore Wrapper:** API credentials (`accessKeyId`, `secretAccessKey`, optional Tier 2 tokens) and any cached unwrapped `MK` are encrypted locally using an AES-256-GCM key stored in **Android Keystore** (StrongBox-backed when available, TEE fallback).
2. **Disable Cloud Auto-Backup:** `android:allowBackup="false"` and explicit exclusions in `data_extraction_rules.xml` and `backup_rules.xml` ensure Android never uploads keys or credentials to Google Drive backups.
3. **Credential Manager Separation:**
   * Invoke `CreatePasswordRequest` strictly for the **Vault Passphrase** (`id = "ciphersilo:<bucketName>"`).
   * **Never** prompt saving the 24-word BIP39 recovery key alongside the passphrase in the same Google account.
   * Always handle unsupported/canceled/missing-credential exceptions gracefully for de-Googled `foss` builds.
4. **Zero Secret Logging:** Never write passphrases, BIP39 words, MK/DEKs, API keys, `Authorization` headers, or decrypted filenames to Logcat, crash reports, or diagnostic exports.

---

## 8. Threat Model & Non-Goals

### Protected Against
* **Storage provider compromise or curiosity** (Cloudflare, AWS, Backblaze, self-hosted S3 operator): sees only opaque object keys (`blobs/<shard>/<blobId>.enc`), approximate blob sizes (rounded up by 32 B + 16 B/chunk), sync timing, and `vault.json` KDF parameters.
* **Ciphertext tampering, truncation, reordering, or cross-file/cross-key swapping:** defeated by Poly1305 tags and AD bindings on every chunk, envelope, and wrapped DEK.
* **Loss of passphrase:** recovered via the offline 24-word BIP39 recovery key.
* **Device loss or clear-app-data:** vault restores cleanly from the bucket; local Android Auto Backup contains nothing sensitive.
* **Concurrent multi-device writes without S3 locks:** per-device append-only journals avoid conditional writes entirely.

### Out of Scope / Non-Goals (v1)
* **Traffic-analysis & size hiding:** Exact file sizes (minus framing overhead) and upload timestamps remain observable by the bucket provider.
* **Malicious/rollback provider serving stale journals:** Without an external trusted anchor, a malicious bucket operator could withhold recent journal files (append-only visibility).
* **Compromised unlocked Android device:** An attacker with live root/OS control while the vault is unlocked can read in-memory keys and local media.
* **Server-side deduplication across different vaults:** Each vault uses independent random keys and random `blobId`s.
