# CipherSilo — Antigravity Agent Playbook

Operational guide for running **Neon** (orchestrator), **Helium** (core/systems), and **Hydrogen** (UI/product) in terminal mode with **`gh` CLI** and **Git worktrees**, while you inspect, run on device, and monitor Logcat in **Android Studio**.

---

## 1. Local Prerequisites Check

Before kicking off M0, confirm these tools work in your terminal:
* `git --version`
* `gh auth status` (logged in to your GitHub account)
* `java -version` (JDK 17 or 21 matching your Android Gradle Plugin)
* `$ANDROID_HOME` set (so headless `./gradlew` builds find the Android SDK from any worktree)
* `docker --version` (for spinning up local **MinIO** integration tests during M2–M6 — zero cloud credentials touched by agents)

---

## 2. Create Repo & Worktree Layout (One-Time Setup)

Keep one clean main checkout for **Android Studio & Neon integration**, and dedicated **Git worktrees** sibling directories for **Helium** and **Hydrogen** so agents never overwrite each other's uncommitted edits or Gradle locks.

```bash
# 1. Create local project folder & copy docs/BLUEPRINT.md + docs/AGENT_PLAYBOOK.md in
mkdir -p ~/dev/ciphersilo && cd ~/dev/ciphersilo
git init -b main

# 2. Add MIT LICENSE, docs/, and initial commit, then create public GitHub repo
gh repo create ciphersilo --public --source=. --remote=origin --description "Zero-server, client-side encrypted, bring-your-own-bucket Android backup app"
git push -u origin main

# 3. Create isolated sibling worktrees for parallel agents (after M0 scaffold is merged to main!)
git worktree add ../ciphersilo-helium -b feat/helium-core main
git worktree add ../ciphersilo-hydrogen -b feat/hydrogen-ui main
```

**Why sibling worktrees work cleanly with Android Studio:**
* Open **`~/dev/ciphersilo`** in **Android Studio** (always pointing at `main` or whichever PR branch you want to test on your physical phone / inspect Logcat).
* **Neon** works in `~/dev/ciphersilo` (scaffolding, locking `:core:model`, reviewing PRs via `gh pr diff`, merging, keeping `main` green).
* **Helium** works strictly inside `~/dev/ciphersilo-helium` on `:core:*` modules.
* **Hydrogen** works strictly inside `~/dev/ciphersilo-hydrogen` on `:feature:*` modules.
* **Important Gradle tip:** Pass `--no-daemon` or keep a reasonable `org.gradle.jvmargs` in `gradle.properties` if both agents run `./gradlew` simultaneously on limited RAM, or have Neon serialize heavy Gradle test runs.

---

## 3. Hard Guardrails (Install as Antigravity Skills / Rules)

Paste these non-negotiable invariants into your Antigravity project rules so every subagent obeys them automatically:

1. **Zero Secret Leaks:** Never log passphrases, BIP39 words, API keys, Auth headers, or decrypted filenames. Never generate or commit `.jks` / `.keystore` signing files into Git.
2. **No Conditional Writes:** Never add `If-Match` or `If-None-Match` headers to default S3 writes (breaks Backblaze B2). Leave `Range` unsigned in SigV4.
3. **Local Delete Never Propagates:** Deleting a photo locally on Android must NEVER remove its encrypted cloud backup. Only explicit user deletion in the Vault tab removes remote objects.
4. **Opaque Keys Only:** Never put plaintext filenames, folder names, or MIME types inside S3 object keys.
5. **Streaming Only:** Never read entire media files into a `ByteArray` in memory. Always stream `4 MiB` chunks and buffer ~`8 MiB` (`>= 5 MiB`) per S3 multipart upload part.
6. **Batch Journal Writes:** Never emit one remote journal object per file during bulk uploads; batch mutations into `pending_journal_ops` and flush once per sync cycle.
7. **Credential Manager Safety:** Trigger `CreatePasswordRequest` for the **Vault Passphrase only** (never auto-save the 24-word BIP39 phrase alongside it). Always catch unsupported/canceled exceptions cleanly for de-Googled `foss` builds.
8. **MinIO Only for Tests:** Never ask for or run destructive tests against real R2/AWS/B2 buckets. Spin up local MinIO via Docker on `http://127.0.0.1:9000`.
9. **Module Ownership Strictness:** Helium edits only `:core:*`; Hydrogen edits only `:feature:*`; Neon owns `:core:model`, `:app`, `docs/CRYPTO.md`, and merges.
10. **PR + Test Gate:** Every milestone lands through a branch + `gh pr create` with passing `./gradlew testDebugUnitTest` and flavor builds (`assemblePlayDebug` & `assembleFossDebug`).

---

## 4. Branch & PR Hygiene (Terminal Workflow)

```bash
# Subagent finishes a task inside its worktree (e.g., ~/dev/ciphersilo-helium)
git add -A
git commit -m "core(crypto): implement 4 MiB XChaCha20-Poly1305 chunk stream"
git push -u origin feat/helium-core
gh pr create --title "M1: Core crypto engine" --body "Passes round-trip, tamper, truncation, and RAM-bound tests."

# Neon reviews and merges from ~/dev/ciphersilo
gh pr list
gh pr diff <pr-number>
gh pr checks <pr-number>
gh pr merge <pr-number> --squash --delete-branch

# Sync worktrees before starting next milestone
git -C ~/dev/ciphersilo pull origin main
git -C ~/dev/ciphersilo-helium rebase origin/main
git -C ~/dev/ciphersilo-hydrogen rebase origin/main
```

---

## 5. Starter Prompt to Hand to Neon (Milestone M0)

Copy-paste this when you launch **Neon** inside `~/dev/ciphersilo`:

> Read `docs/BLUEPRINT.md` and `docs/AGENT_PLAYBOOK.md` completely. Do NOT write application feature logic yet. Execute **Milestone M0** only:
> 1. Draft `docs/CRYPTO.md` freezing the exact binary framing for `vault.json`, `4 MiB` XChaCha20-Poly1305 chunks (header, AD binding, nonce derivation), Argon2id parameters, 24-word BIP39 recovery wrapping, and ~`8 MiB` S3 multipart chunk aggregation.
> 2. Scaffold the multi-module Gradle Android project for **CipherSilo** (`com.calebms.ciphersilo`, `minSdk = 28`, MIT `LICENSE`, `play` and `foss` product flavors, version catalog `libs.versions.toml`, `android:allowBackup="false"`, and all modules listed in Blueprint Section 10).
> 3. Define clean, locked Kotlin domain interfaces in `:core:model` (`StorageProvider`, `CryptoEngine`, `VaultRepository`, `BackupRule`, `SyncState`, `UsageLedgerEvent`, typed error hierarchy).
> 4. Add `.github/workflows/ci.yml` to build `playDebug`, `fossDebug`, and run unit tests on every PR, plus a skeleton `site/` folder ready for Cloudflare Pages (`ciphersilo.calebms.com`).
> 5. Verify both flavors compile via `./gradlew assemblePlayDebug assembleFossDebug`, commit on `feat/m0-scaffold`, push via `gh`, and open a PR for my review before creating the Helium and Hydrogen worktrees.

---

## 6. Quick MinIO Setup Command (For M2+ Verification)

Agents can spin up a disposable local S3 server anytime without cloud keys:

```bash
docker run -d --name ciphersilo-minio \
  -p 9000:9000 -p 9001:9001 \
  -e MINIO_ROOT_USER=minioadmin \
  -e MINIO_ROOT_PASSWORD=minioadmin \
  minio/minio server /data --console-address ":9001"
```

---

## 7. Cloudflare Pages Setup (`ciphersilo.calebms.com`)

Once `site/` exists on `main`:
1. In Cloudflare Dashboard -> **Workers & Pages** -> **Create** -> **Pages** -> connect the public `calebms/ciphersilo` GitHub repo.
2. Set **Root directory** / **Build output directory** to `site` (no build command needed for plain HTML/CSS/Tailwind static output).
3. Under **Custom domains**, add `ciphersilo.calebms.com` (Cloudflare auto-creates the DNS record).
4. Use `https://ciphersilo.calebms.com/privacy` as your Privacy Policy URL in Google Play Console.