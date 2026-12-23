# CipherSilo Release Checklist

This checklist covers deploying the static site, signing tagged GitHub Releases (`foss` flavor APK), and shipping the Google Play build (`play` flavor AAB).

---

## 1. Static Site & Privacy Policy (Cloudflare Pages)

1. In Cloudflare Dashboard → **Workers & Pages** → **Create** → **Pages** → connect `caleb-ms/ciphersilo`.
2. Configure build settings:
   - **Framework preset:** None
   - **Build command:** *(leave empty)*
   - **Build output directory:** `site`
3. Attach custom domain: **`ciphersilo.calebms.com`**.
4. Verify all routes load over HTTPS with zero broken links:
   - `https://ciphersilo.calebms.com/`
   - `https://ciphersilo.calebms.com/setup/`
   - `https://ciphersilo.calebms.com/crypto/`
   - `https://ciphersilo.calebms.com/privacy/` *(Privacy Policy URL for Google Play)*

---

## 2. Release Keystore & GitHub Actions Secrets (`foss` + `play`)

> **Never commit `.jks`, `.keystore`, or `.p12` files or passwords to git.**

1. Generate a release upload keystore locally (stored outside the repo, e.g. `~/keys/`):
   ```bash
   mkdir -p ~/keys
   keytool -genkeypair -v \
     -keystore ~/keys/ciphersilo-release.jks \
     -alias ciphersilo \
     -keyalg RSA -keysize 4096 -validity 10000
   ```
2. Back up the keystore and passwords in a secure password manager.
3. Base64-encode the keystore without line wraps:
   ```bash
   base64 -w 0 ~/keys/ciphersilo-release.jks
   ```
4. Add these repository secrets in GitHub (**Settings → Secrets and variables → Actions**):
   - `FOSS_KEYSTORE_BASE64` — Base64 output from step 3
   - `FOSS_KEYSTORE_PASSWORD` — keystore store password
   - `FOSS_KEY_ALIAS` — `ciphersilo`
   - `FOSS_KEY_PASSWORD` — key password
5. Trigger a tagged release:
   ```bash
   git tag -a v1.0.0 -m "CipherSilo v1.0.0"
   git push origin v1.0.0
   ```
6. `.github/workflows/release.yml` will automatically:
   - Run all JVM unit tests and live MinIO integration tests.
   - Build `assembleFossRelease` APK and `bundlePlayRelease` AAB.
   - Verify `playRelease` merged manifest omits `MANAGE_EXTERNAL_STORAGE` and sets `android:allowBackup="false"`.
   - Attach the `foss` APK and `SHA256SUMS.txt` to the GitHub Release.
   - Upload the `play` AAB as a workflow artifact (`ciphersilo-play-aab`).

---

## 3. Google Play Console Checklist (`play` Flavor)

- [ ] **Artifact:** Upload `app-play-release.aab` from the `ciphersilo-play-aab` workflow artifact (or locally signed `bundlePlayRelease`).
- [ ] **Permissions Check:** Confirm `MANAGE_EXTERNAL_STORAGE` is **absent** from the merged `playRelease` manifest.
- [ ] **Android Auto Backup:** Confirm `android:allowBackup="false"` and `@xml/data_extraction_rules` are present.
- [ ] **Privacy Policy URL:** `https://ciphersilo.calebms.com/privacy`
- [ ] **Data Safety Form:**
  - Does the app collect or share user data with developer servers? **No** (zero developer-owned backend servers, zero analytics, zero telemetry, zero crash reporting SDKs).
  - Data sent to user-configured S3 endpoints is end-to-end encrypted on device (`xchacha20poly1305-argon2id-blake3-v1`) before leaving the device.
- [ ] **Credential Manager:** Passphrase save/restore uses Jetpack Credential Manager strictly for the vault passphrase (never the 24-word BIP39 recovery key).
- [ ] **Store Listing Review:** Double-check screenshots redact bucket names/endpoints/keys, and confirm trademark/name availability for "CipherSilo".
- [ ] **Testing Track:** Ship to Internal Testing first, verify onboarding (R2/B2/S3/MinIO), auto-backup, lock/unlock, and passphrase rotation on a physical device.
