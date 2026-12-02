# Cloudora Android Automatic Updates Setup (Client & Agent)

Both Android apps (`android-client` / `com.cloudora.client` and `android-agent` / `com.pocketcloud.agent`) support automatic in-app updates via **GitHub Releases** for `Srinath-Badaveni/CLOUDORA`.

---

## 1. Create a Release Keystore (One-Time Setup)

Android requires every update of an installed app to be signed with the **same** signing certificate. Keep this keystore safe and never commit it to Git.

Run in PowerShell / Terminal:
```bash
keytool -genkeypair -v -keystore cloudora-release.jks -alias cloudora -keyalg RSA -keysize 2048 -validity 10000
```

Encode the `.jks` file to Base64:
- **Windows PowerShell:**
  ```powershell
  [Convert]::ToBase64String([IO.File]::ReadAllBytes("cloudora-release.jks")) | Set-Clipboard
  ```
- **Linux / macOS:**
  ```bash
  base64 -w 0 cloudora-release.jks
  ```

---

## 2. Add GitHub Repository Secrets

In your GitHub repository (`Srinath-Badaveni/CLOUDORA`), go to **Settings -> Secrets and variables -> Actions -> New repository secret** and add:

| Secret Name | Value |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | Base64 string of `cloudora-release.jks` |
| `ANDROID_KEYSTORE_PASSWORD` | Your keystore password |
| `ANDROID_KEY_ALIAS` | Key alias (e.g., `cloudora`) |
| `ANDROID_KEY_PASSWORD` | Key password (usually same as keystore password) |

The client workflow still builds when these secrets are absent, but skips release publishing until signing is configured.

---

## 3. Release Tag & Asset Naming

Because both apps live in the same repository, each workflow publishes releases with a distinct tag prefix and asset prefix:

- **Cloudora Client (`android-client`):**
  - Tag: `client-v1.0.<run_number>`
  - Assets: `cloudora-client-release.apk`, `cloudora-client-release.apk.sha256`, `update-metadata.json`
- **Cloudora Agent (`android-agent`):**
  - Tag: `agent-v1.0.<run_number>`
  - Assets: `cloudora-agent-release.apk`, `cloudora-agent-release.apk.sha256`, `update-metadata.json`

`versionCode` automatically increments on every GitHub Actions run (`github.run_number + 1`).

---

## 4. Mandatory vs Optional Updates

- **Automatic on push to `main`:** Creates an optional update (`mandatory: false`). Users can tap **Later** (dismissed for that `versionCode`) or **Update Now**.
- **Manual trigger (`Actions -> Run workflow`):** You can check **Mark this release as a mandatory update** (`mandatory: true`) and optionally provide custom release notes. Mandatory updates cannot be dismissed on launch.

---

## 5. First-Time Migration Note

If your phone currently has an older **debug-signed** APK installed, Android will reject the first **release-signed** APK because the signing keys differ.
1. Install the first signed release APK once (uninstall the old debug APK if needed).
2. All future updates downloaded through the in-app updater will share the same release key, preserving all app settings, credentials, and paired devices without uninstalling.
