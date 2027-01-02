# Google Drive Setup (Zero-GMS OAuth 2.0 PKCE)

CipherSilo connects to Google Drive using **OAuth 2.0 Authorization Code with PKCE** through the system browser and a localhost loopback redirect (`http://127.0.0.1:<port>/callback`).

- **Zero Google Play Services** (`FOSS_CLEAN_ZERO_GMS` preserved on `foss` builds).
- **Zero WebView login.**
- **Minimal non-sensitive scope:** `https://www.googleapis.com/auth/drive.appdata` (hidden app-data folder). CipherSilo can only see its own encrypted vault — never your personal Drive files.
- **Disconnecting safely:** Tapping **Disconnect Bucket** in Settings revokes/clears local tokens stored in Android Keystore without deleting your encrypted cloud backup.

## Configuring `GOOGLE_DRIVE_CLIENT_ID`

1. Open [Google Cloud Console](https://console.cloud.google.com/) and select or create a project.
2. Enable the **Google Drive API** (*APIs & Services → Library → Google Drive API*).
3. Configure the **OAuth consent screen** (*External* or *Internal*) and add the non-sensitive scope:
   ```
   https://www.googleapis.com/auth/drive.appdata
   ```
4. Go to *APIs & Services → Credentials → Create Credentials → OAuth client ID*.
   - Application type: **Desktop app** (supports RFC 8252 loopback redirects `http://127.0.0.1:<port>/callback` with PKCE).
5. Copy the generated Client ID (`<id>.apps.googleusercontent.com`) and optional Client Secret (`GOCSPX-...` — Google requires `client_secret` during token exchange/refresh for Desktop app OAuth clients even when PKCE is enabled). You can supply them in any of three ways:
   - Pass them at build time via Gradle properties:
     ```bash
     ./gradlew assemblePlayDebug \
       -PGOOGLE_DRIVE_CLIENT_ID=YOUR_CLIENT_ID.apps.googleusercontent.com \
       -PGOOGLE_DRIVE_CLIENT_SECRET=YOUR_CLIENT_SECRET
     ```
   - Export them as environment variables:
     ```bash
     export GOOGLE_DRIVE_CLIENT_ID=YOUR_CLIENT_ID.apps.googleusercontent.com
     export GOOGLE_DRIVE_CLIENT_SECRET=YOUR_CLIENT_SECRET
     ```
   - Or enter them directly in CipherSilo's **Google Drive Setup → Custom OAuth Client ID** section during onboarding.

> Note: Google Drive tokens and any configured `client_secret` are stored strictly encrypted inside Android Keystore, are wiped on **Disconnect Bucket**, and are never logged. CipherSilo keeps the exact same encrypted vault layout (`vault.json`, `manifests/`, `blobs/`, `thumbs/`, `devices/`) as S3, GCS, and WebDAV.
