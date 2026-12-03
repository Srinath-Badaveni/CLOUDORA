# Cloudora Zero-Knowledge End-to-End Encryption (E2EE) — Cryptographic Design, Threat Model & Security Report

> **Status:** Implemented across Backend Relay, Termux Storage Agent, Web PWA, and Android Client; verified via automated backend/crypto security suite and frontend TypeScript/Vite build. *(Note: Android Kotlin modules require CI/Gradle build verification; see Section 6.)*

---

## 1. Threat Model & Trust Boundaries

### Untrusted / Semi-Trusted Components
- **Backend Relay (`backend/`)**: Express server, `/ws/agent`, `/ws/client` — treated as an **untrusted ciphertext relay**.
- **Database (`MongoDB`)**: Stores only public keys, encrypted key envelopes, opaque blind-indexed metadata, and encrypted thumbnails.
- **Network & Hosting Intermediaries**: Reverse proxies, TLS terminators, CDN/hosting providers.
- **Storage Media at Rest**: Physical files stored on `.cloudora-vault/<fileId>.clde` are encrypted ciphertext blobs.

### Trusted Endpoints
- **Authorised User Endpoints** (Web PWA browser with unlocked Vault, Android Client with Android Keystore-protected `VRK`).
- Only authorised endpoints hold private keys (`boxSecretKey`, `signSecretKey`) and unwrap `VRK` / `FEK`.

---

## 2. Cryptographic Primitives & Key Hierarchy

All cryptography uses **libsodium** (`libsodium-wrappers-sumo` in JS/TS, `lazysodium-android` in Kotlin) and platform keystores — **zero custom cryptographic algorithms**.

| Purpose | Algorithm / Primitive | Details |
| :--- | :--- | :--- |
| **Streaming File Encryption** | `crypto_secretstream_xchacha20poly1305` | 256-bit random `FEK` per file, 24-byte header, `4 MiB` plaintext chunks (`4 MiB + 17 B` ciphertext). Per-chunk AD: `chunk:<fileId>:v<keyVersion>:<chunkIndex>`. `TAG_FINAL` prevents truncation. |
| **Metadata & Thumbnail AEAD** | `crypto_aead_xchacha20poly1305_ietf` | Encrypts `{ name, relativePath, parentPath, mimeCategory, size, modifiedAt }` with AD `meta:<entryId>`, and thumbnails with AD `thumb:<entryId>`. |
| **Key Derivation (KDF)** | `crypto_kdf_derive_from_key` | Derives domain-separated 256-bit subkeys from `VRK`: `CLDRMETA` (metadata), `CLDRINDX` (blind index), `CLDRTHMB` (thumbnails), `CLDRFEKW` (FEK wrapping). |
| **Blind Path Indexing** | `crypto_generichash` (BLAKE2b-256 keyed) | `HMAC/keyed-hash(K_idx, normalizedPath)` produces opaque 64-char hex `parentId` / `entryId` for folder queries without leaking folder names. |
| **Device Key Agreement** | X25519 (`crypto_box_easy`) + Ed25519 (`crypto_sign_detached`) | Approving trusted device wraps `VRK` for target device's `boxPublicKey` and signs `(targetDeviceId, senderDeviceId, keyVersion, boxPub, nonce, ciphertext)` with Ed25519. |
| **Password / Recovery / Share KDF** | Argon2id (`crypto_pwhash`, `ALG_ARGON2ID13`) | Derives 256-bit key from Recovery Phrase or Share Passcode with random 16-byte salt. |
| **Browser Key Protection** | Web Crypto non-extractable `AES-256-GCM` | Wrapping key (`extractable: false`) stored in IndexedDB (`cloudora-e2ee-keystore`) seals device private keys & `VRK`. |
| **Android Key Protection** | Android Keystore `MasterKey` (`AES256_GCM`) + `EncryptedSharedPreferences` | Protects local `VRK` and session credentials; `android:allowBackup="false"`. |

---

## 3. Residual Metadata Visible to the Backend

Even in a zero-knowledge system, the relay requires minimal routing metadata to function:
- `userId`, `deviceId`, `volumeKey` (`internal` | `microsd`)
- Opaque `fileId` / `entryId` / `parentId` (random IDs or keyed BLAKE2b blind indexes)
- Ciphertext byte sizes (`total_size`, `bytes_transferred`) and `key_version`
- Timestamps (`created_at`, `updated_at`, `modified_at`)
- IP addresses and event types in `audit_logs` (plaintext filenames and paths are scrubbed)
- Share `download_count`, `max_downloads`, `expires_at`

**Never visible to the backend:** plaintext file contents, plaintext `FEK`s, `VRK`, private keys, plaintext filenames, folder names, MIME types, search queries, or plaintext thumbnails.

---

## 4. Incident, Recovery & Lifecycle Scenarios

1. **A device is lost**:
   - The user revokes the lost device in **Devices -> Revoke & Rotate** (`/api/keys/device/:id/revoke` + `/api/keys/rotate`).
   - The server immediately refuses key-envelope requests (`403 Forbidden`) for the revoked device, and active devices rotate `VRK` to `keyVersion + 1`.
   - New files and newly rotated file versions cannot be decrypted by the lost device.
2. **A device is revoked**:
   - Its `device_keys` record is marked `revoked` and all its `vault_envelopes` are deleted.
   - Because `VRK` is rotated to `keyVersion + 1`, the revoked device cannot decrypt any newly encrypted file versions. *(Note: files previously downloaded & cached locally on the device prior to revocation remain accessible on that device.)*
3. **A user forgets their account password**:
   - Account login password (server-side Argon2id) is separate from the E2EE `VRK`. If the user resets or regains account access, they can still unlock their vault using any **trusted device** or their **Recovery Key** (`/api/keys/recovery`).
4. **Recovery keys are lost**:
   - If *all* trusted devices are lost **and** the Recovery Key is lost, encrypted files are **permanently unrecoverable** (a fundamental property of zero-knowledge encryption; the backend cannot reset or bypass E2EE keys).
5. **A recipient already downloaded a shared file**:
   - Revoking a share link (`DELETE /api/files/shares/:token`) prevents any *future* ciphertext downloads from the relay, but cannot remotely delete plaintext bytes a recipient has already downloaded and decrypted.

---

## 5. Security Verification Test Report

Executed against the live Express + WebSocket + In-Memory MongoDB + Storage Agent stack:

| Test Case | Command | Result |
| :--- | :--- | :--- |
| **E2EE Security Suite (`backend/tests/e2ee_security.test.js`)** | `cd backend; npm run test:e2ee` | **PASS** — `✅ All 8 Zero-Knowledge E2EE Security Verification Tests PASSED!` |
| 1. Intercepted WS traffic contains no plaintext | `e2ee_security.test.js` | **PASS** — Inspected all text & binary WS frames; zero plaintext content or filename leaks. |
| 2. Database records contain no plaintext contents/keys | `e2ee_security.test.js` | **PASS** — Inspected `file_metadata_cache`, `transfers`, `file_thumbnails`, `shared_links`, `audit_logs`, `device_keys`, `vault_envelopes`. |
| 3. Invalid authentication tags fail decryption | `e2ee_security.test.js` | **PASS** — Flipping 1 byte in ciphertext caused `crypto_secretstream_xchacha20poly1305_pull` to return `false`. |
| 4. Modified, reordered & truncated chunks rejected | `e2ee_security.test.js` | **PASS** — Reordered chunk (chunk 1 at index 0) rejected; truncated stream lacks `TAG_FINAL`. |
| 5. Unauthorised devices cannot obtain file keys | `e2ee_security.test.js` | **PASS** — Pending device (`403`), unknown device (`404`), private-key submission (`400`). |
| 6. Revoked devices cannot decrypt rotated key versions | `e2ee_security.test.js` | **PASS** — Revoked device gets `403` on envelope and cannot unwrap `v2` `FEK` with `v1` `VRK`. |
| 7. Backend logs never contain sensitive content | `e2ee_security.test.js` | **PASS** — Captured `console.log`/`warn`/`error`; zero plaintext content or filename leaks. |
| 8. Large multi-chunk (`5.5 MiB`) transfer + resume | `e2ee_security.test.js` | **PASS** — Interrupted after chunk 0, resumed at exact ciphertext offset, decrypted byte-for-byte. |
| **Core Integration Suite (`backend/tests/milestone1.test.js`)** | `cd backend; npm test` | **PASS** — `✅ All PocketCloud Milestone 1–6 integration tests passed!` (including rejecting plaintext uploads with `400`). |
| **Web PWA TypeScript + Vite Build** | `cd frontend; npm run build` | **PASS** — `tsc && vite build` exited 0 (`1658 modules transformed`). |

---

## 6. Verification Limitations & Next Steps

- **Android Kotlin Modules (`android-agent/`, `android-client/`)**: Gradle/Android SDK is not installed in this local environment, so `E2eeCrypto.kt`, `ClientPrefs.kt`, `CloudApiClient.kt`, and `SafStorageAdapter.kt` were not compiled or executed locally; they should be verified in the GitHub Actions Android APK workflow (`.github/workflows/android-apk.yml` and `.github/workflows/android-client-apk.yml`).
- **Independent Audit**: Do not claim production-grade certification until the Android builds pass CI and an independent cryptographic review is completed.
