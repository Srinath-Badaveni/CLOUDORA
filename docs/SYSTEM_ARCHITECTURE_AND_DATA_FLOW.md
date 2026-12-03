# Cloudora (PocketCloud) — Complete System Architecture, File Lifecycle, Transfers & Caching Design

This document provides a comprehensive technical reference for **Cloudora** (internally also referenced as *PocketCloud*), covering the end-to-end system architecture, how files are structured and indexed, how files are transferred and reconstructed across networks, every caching layer, and the security model.

---

## 1. High-Level System Architecture

Cloudora turns an Android device (e.g., Redmi 9 Power) into a personal cloud storage node accessible from anywhere over the internet without requiring port forwarding, static IPs, or VPNs. It achieves this via a **reverse-tunneled relay architecture**:

```mermaid
flowchart LR
    subgraph Clients["User Clients"]
        PWA["Web PWA<br/>(React + Vite + sw.js)"]
        AC["Android Client<br/>(Kotlin + Compose + WorkManager)"]
    end

    subgraph Relay["Cloud Relay Server (backend/)"]
        API["Express REST API<br/>(/api/*)"]
        CHub["Client WebSocket Hub<br/>(/ws/client)"]
        AHub["Agent WebSocket Hub<br/>(/ws/agent)"]
        DB[("MongoDB<br/>users, devices, storage_volumes,<br/>file_metadata_cache, file_thumbnails,<br/>transfers, shared_links, audit_logs, sessions")]
    end

    subgraph StorageNode["Storage Node (Phone)"]
        Agent["Android Storage Agent<br/>(android-agent / Kotlin)<br/>or Termux Agent (android-storage-agent)"]
        SAF["SafStorageAdapter<br/>(Android SAF DocumentFile)"]
        Vols[("Storage Volumes<br/>internal & microsd")]
    end

    PWA <-->|"HTTPS REST + WSS /ws/client"| API
    PWA <-->|"Real-time events"| CHub
    AC <-->|"HTTPS REST (OkHttp)"| API
    API <--> DB
    AHub <--> DB
    AHub -->|"Push events"| CHub
    Agent -->|"Outbound Persistent WSS (/ws/agent)<br/>JSON RPC + Binary Frames"| AHub
    Agent <--> SAF
    SAF <--> Vols
```

### Core Subsystems

| Subsystem | Directory | Tech Stack | Role |
| :--- | :--- | :--- | :--- |
| **Relay Backend** | `backend/` | Node.js, Express, `ws`, MongoDB, Argon2, Helmet | Central auth, session store, metadata/thumbnail cache, REST-to-WebSocket RPC bridge, binary chunk streaming relay, encrypted share links. |
| **Android Storage Agent** | `android-agent/` | Kotlin, Jetpack Compose, OkHttp, Android SAF (`DocumentFile`), `EncryptedSharedPreferences`, WorkManager | Runs on the host phone (`AgentForegroundService`), maintains persistent outbound WebSocket to `/ws/agent`, executes file RPCs & chunked transfers on `internal` and `microsd` volumes. |
| **Termux Storage Agent** | `android-storage-agent/` | Node.js, `ws`, POSIX `fs` | Alternative/legacy storage agent for Termux environments using direct filesystem paths (`fsVolumeBase.js`, `transferManager.js`). |
| **Web PWA** | `frontend/` | React, TypeScript, Vite, Service Worker (`sw.js`) | Browser/installable PWA client with virtualized file grids/lists, drag-and-drop chunked uploads, inline previews, and offline shell caching. |
| **Android Client** | `android-client/` | Kotlin, Jetpack Compose, OkHttp, WorkManager | Companion app for secondary Android devices with remote file browsing, downloads, and automated background folder backup (`FolderBackupWorker`). |

---

## 2. Network & WebSocket Protocol Design

Because mobile devices sit behind Carrier-Grade NAT (CGNAT) and dynamic IPs, the **Agent always initiates the connection outbound** to the Relay.

### 2.1 Dual WebSocket Hubs
1. **Agent Hub (`/ws/agent`, `backend/src/ws/agentHub.js`)**
   - Unauthenticated at TCP upgrade; must send `DEVICE_REGISTER` within **15 seconds** (`authTimer`), supplying `deviceId` and `deviceToken` (verified against Argon2id `token_hash` in MongoDB).
   - `maxPayload` is capped at **16 MiB** (`16 * 1024 * 1024`).
   - Maintains `activeAgents` (`Map<deviceId, { ws, userId, lastHeartbeatMs, telemetry }>`), `pendingRpcs` (`Map<requestId, Promise>`), and `activeDownloads` (`Map<transferId, streamHandlers>`).
   - **Heartbeat & Watchdog**: Agent sends `HEARTBEAT` (with battery percentage & temperature) every **30 seconds**; OkHttp also sends WebSocket-level pings every **25 seconds**. A server-side watchdog runs every **15 seconds** and marks a device offline if `now - lastHeartbeatMs > heartbeatTimeoutMs` (default **90,000 ms**).
   - **Reconnect**: On socket failure/close (except `4003` revoked/auth failure), `PocketCloudClient` uses exponential backoff capped at **60 seconds** plus random jitter (`0..1000 ms`), and listens to `ConnectivityManager.NetworkCallback` to trigger `reconnectNow()` immediately when connectivity returns.

2. **Client Hub (`/ws/client`, `backend/src/ws/clientHub.js`)**
   - Authenticated during HTTP `upgrade` using `express-session` (`cloudora.sid`).
   - Maps `userId -> Set<WebSocket>`.
   - Pushes real-time state updates (`DEVICE_ONLINE`, `DEVICE_OFFLINE`, `STORAGE_STATUS_UPDATE`, `UPLOAD_PROGRESS`, `CATALOG_UPDATED`) so the Web UI refreshes without polling.

### 2.2 Binary Frame Wire Format
File chunks (`UPLOAD_CHUNK` and `DOWNLOAD_CHUNK`) are never base64-encoded inside JSON. Instead, both `backend/src/ws/agentHub.js` and `android-agent/.../Protocol.kt` use a compact binary frame:

```text
+-----------------------+------------------------------+-------------------------------+
| 4 bytes (UInt32 BE)   | N bytes (UTF-8 JSON)         | Remaining bytes               |
| headerLength (N)      | Frame Header Metadata        | Raw Binary Chunk Payload      |
+-----------------------+------------------------------+-------------------------------+
```

The JSON header contains:
- `protocolVersion`: `"1.0"`
- `type`: `"UPLOAD_CHUNK"` or `"DOWNLOAD_CHUNK"`
- `requestId`, `transferId`, `deviceId`
- `chunkIndex`, `offset`, `length`, `totalSize` (on downloads)
- `chunkSha256`: hex-encoded SHA-256 of the chunk payload

---

## 3. How Files Are Structured, Virtualized & Indexed

### 3.1 Storage Volume Virtualization
Devices expose up to two logical volumes: `internal` and `microsd`.
- On **Android (`SafStorageAdapter.kt`)**, the user grants persistent Storage Access Framework (SAF) tree URIs (`takePersistableUriPermission` with read/write flags), stored encrypted in `CredentialStore`.
  - Volume capacity (`totalBytes`, `usedBytes`, `availableBytes`) is queried via `DocumentsContract` + `ParcelFileDescriptor` + `Os.fstatvfs()`.
  - Writability is actively probed by creating and deleting a `.pocketcloud_probe_<timestamp>` file.
- **Path Normalization & Security (`PathSanitizer.kt` & `files.js`)**:
  - All paths are relative to the volume root (e.g., `DCIM/Camera/IMG_001.jpg`).
  - Null bytes (`\0`), `..` traversal segments, and backslashes (`\`) are rejected.
  - Filenames are Unicode-normalized (`NFC`), stripped of unsafe characters (`[/\\<>:"|?*\x00-\x1f]`), guarded against Windows reserved names (`CON`, `PRN`, `AUX`, `NUL`, `COM1..9`, `LPT1..9`), and capped at 200 characters while preserving extensions.

### 3.2 File Metadata Schema & Categorization
Every file or directory is represented by a `FileEntryDto`:
- `name`: Display filename
- `relativePath`: Volume-relative path
- `volumeKey`: `"internal"` | `"microsd"`
- `isDir`: Boolean
- `size`: Byte length (`0` for directories)
- `modifiedAt`: ISO-8601 timestamp
- `mimeCategory`: Derived from extension (`folder`, `image`, `video`, `audio`, `pdf`, `text`, `document`, `archive`, `file`)

### 3.3 Full-Volume Index Sync (`INDEX_SYNC`)
To power instant recursive search, category views (Photos, Videos, Documents), and offline browsing:
1. Triggered on agent registration (throttled to once per **15 minutes** unless forced) or via `SYNC_INDEX` RPC from the server (throttled to **15 seconds** in `agentHub.js`).
2. `SafStorageAdapter.scanAllEntries()` performs a Breadth-First Search (BFS) traversal up to **300 directories** and **10,000 files**, skipping `.pocketcloud-tmp` and `.pocketcloud_probe_*`.
3. `PocketCloudClient.launchIndexSync()` generates a `syncId` (UUID) and streams entries in batches of **350** via `INDEX_SYNC` messages.
4. `agentHub.js` performs MongoDB `bulkWrite` upserts into `file_metadata_cache` with composite ID `${deviceId}:${volumeKey}:${relativePath}`, computing `parent_path` for fast folder queries.
5. On `INDEX_SYNC_COMPLETE`, the server deletes any cached documents for that `(deviceId, volumeKey)` whose `sync_id !== syncId` (pruning deleted files), increments `devices.catalog_version`, updates `last_indexed_at.<volumeKey>`, and broadcasts `CATALOG_UPDATED` to `/ws/client`.
6. Immediately after indexing, the agent pre-warms up to **60 media thumbnails** locally (`generateThumbnailBase64`).

---

## 4. How Files Are Transferred & Reconstructed

### 4.1 Resumable Chunked Upload (Client -> Relay -> Agent)
Used by both the **Web PWA** (`FilesPage.tsx`) and **Android Client** (`CloudApiClient.uploadUriInChunks`) for reliable large-file transfers over mobile networks.

```mermaid
sequenceDiagram
    participant C as Client (PWA / Android)
    participant R as Relay Server (Express)
    participant A as Storage Agent (Kotlin)
    participant S as SAF Storage (.pocketcloud-tmp)

    C->>R: POST /api/transfers/upload/init {deviceId, volumeKey, targetDir, fileName, totalSize, sha256, resume}
    R->>A: RPC: UPLOAD_START
    A->>S: Check/create <transferId>.part (re-hash prefix if resume=true)
    A-->>R: UPLOAD_START_ACK {transferId, offset}
    R-->>C: 201 {transferId, offset, chunkSize: 4MB, resumed}

    loop Every 4 MiB chunk from offset
        C->>R: POST /api/transfers/upload/chunk?transferId&offset&chunkIndex (raw binary)
        R->>R: Compute chunkSha256, wrap in Binary Frame
        R->>A: WSS Binary Frame (UPLOAD_CHUNK) [backpressure > 16MB]
        A->>A: Verify chunkSha256 & sequential offset
        A->>S: Append bytes to .part & update full SHA-256 digest
        A-->>R: UPLOAD_PROGRESS (JSON)
        R-->>C: WSS /ws/client UPLOAD_PROGRESS
        R-->>C: 200 {ok: true, bytesTransferred}
    end

    C->>R: POST /api/transfers/upload/finish {transferId}
    R->>A: RPC: UPLOAD_COMPLETE
    A->>A: Verify full-file SHA-256 (delete .part if mismatch)
    A->>S: Resolve uniqueName(), create final DocumentFile, copy .part -> final (64KB buffer), delete .part
    A-->>R: UPLOAD_COMPLETE {fileName, relativePath, size, sha256}
    R-->>C: 201 {ok: true, ...} + broadcast CATALOG_UPDATED
```

Key reconstruction & reliability details:
- **Chunk Size**: **4 MiB** (`4 * 1024 * 1024` bytes).
- **Resumption**:
  - In `android-client`, `ClientPrefs` stores `PendingUploadRecord(transferId, offset, sha256)` keyed by a 32-char SHA-256 `transferKey` (`deviceId|volumeKey|targetDir|fileName|totalSize|sourceUri`).
  - On `UPLOAD_START` with `resume: true`, `TransferEngine` locates `.pocketcloud-tmp/<transferId>.part`, streams its existing bytes through `MessageDigest("SHA-256")` to restore exact hash state, opens the stream in append mode (`"wa"`), and returns `initialOffset`.
  - The client skips `serverOffset` bytes in the source `InputStream` (`skipFully`) and resumes from the exact byte boundary.
- **Two-Stage Staging & Reconstruction**:
  - Uploads are never written directly to the final destination until complete. They accumulate in `.pocketcloud-tmp/<transferId>.part`.
  - On `UPLOAD_COMPLETE`:
    - **Android SAF (`TransferEngine.kt`)**: Verifies full-file SHA-256, resolves name collisions via `PathSanitizer.uniqueName` (e.g., `file (1).jpg`), creates the target `DocumentFile` with resolved MIME type, streams `.part` into the final `DocumentFile` in 64 KiB buffers, and deletes `.part`.
    - **Termux Node Agent (`transferManager.js`)**: Calls `fs.fsyncSync`, verifies SHA-256, and atomically moves `.part` to the final path using `fs.renameSync`.
- **Client Retry & Backpressure**:
  - Web PWA retries failed chunks up to 3 times (`1200ms * attempt`).
  - Android Client retries 5xx/network errors up to 3 times (`700ms * attempt`) and aborts immediately on 4xx.
  - Relay `sendBinaryToDevice()` pauses 25 ms whenever `ws.bufferedAmount > 16 MiB`.

*(Note: A legacy single-stream `POST /api/transfers/upload` endpoint also exists in `transfers.js`, reading `req` into a 4 MiB `Buffer` accumulator and streaming chunks over `/ws/agent`.)*

### 4.2 Streaming Download & Inline Preview (Agent -> Relay -> Client)
1. Client requests `GET /api/transfers/download?deviceId=...&volumeKey=...&path=...&preview=1`.
2. Relay creates a `transfers` record (`status: 'transferring'`), registers callbacks in `activeDownloads` (`registerDownloadStream`), and sends `DOWNLOAD_REQUEST` RPC (`offset: 0, chunkSize: 4MB`).
3. Agent (`TransferEngine.streamDownload`) opens the SAF `InputStream` and reads chunks (`effectiveChunk` clamped between `64 KiB` and `8 MiB`).
4. Before sending each `DOWNLOAD_CHUNK` binary frame, the agent checks `ws.queueSize() > 16 MiB` (OkHttp backpressure) and sleeps 25 ms if saturated.
5. As binary frames arrive at `agentHub.js`, `activeDownloads.get(transferId).onChunk()` is invoked:
   - On the first chunk, it sets `Content-Type` (via `MIME_MAP`), `Content-Length`, `Content-Disposition` (`inline` if `preview=1`, else `attachment`), and `X-Content-Type-Options: nosniff`.
   - Writes each chunk directly to the HTTP `res` stream (`res.write(payload)`) — **zero full-file buffering on the Relay**.
6. On `DOWNLOAD_COMPLETE`, the Relay closes `res.end()`, updates MongoDB `transfers` with `totalSize` and `sha256`, and logs `FILE_DOWNLOADED`.

### 4.3 Automated Folder Backup (`FolderBackupWorker.kt`)
- Runs via Android `WorkManager` in `android-client`.
- Pre-scans selected local SAF folders, checks target device online status and writable volume.
- Compares local files against remote directory listings (cached per-directory in `dirCache` for the run) **and** `ClientPrefs.isFileCommitted(transferKey)`.
- Skips files where `existing[name] == size` or already committed; uploads remaining files via `uploadUriInChunks`, pausing gracefully (`Result.retry()`) after 3 consecutive network errors.

---

## 5. Multi-Layer Caching Architecture

Cloudora uses **7 distinct caching layers** across the Backend, Agent, Web PWA, and Android Client to minimize mobile data/battery usage and keep the UI responsive even when the storage phone is offline.

| Layer | Location | Storage Medium | Keying / Scope | TTL / Eviction / Invalidation |
| :--- | :--- | :--- | :--- | :--- |
| **1. Metadata Cache** | Backend (`files.js`, `agentHub.js`) | MongoDB `file_metadata_cache` | `${deviceId}:${volumeKey}:${relativePath}` (indexed by `device_id, volume_key, parent_path`) | **45s** SWR background refresh on `LIST_FILES`; **60s** throttle on `SYNC_INDEX`; pruned on `INDEX_SYNC_COMPLETE` (`sync_id != current`) and `DELETE`. |
| **2. Thumbnail LRU Cache** | Backend (`files.js`) | In-Memory `Map` (`thumbCache`) | `${deviceId}:${volumeKey}:${cleanPath}` | Max **400 entries** (LRU eviction of oldest key); served with `Cache-Control: private, max-age=86400`. |
| **3. Thumbnail Persistent Cache** | Backend (`files.js`) | MongoDB `file_thumbnails` | `${deviceId}:${volumeKey}:${cleanPath}` | Persistent base64 JPEG (`maxSize: 240`); survives server restarts and offline devices. |
| **4. HTTP ETag Cache** | Backend (`files.js`) & Android Client (`CloudApiClient.kt`) | HTTP `ETag` + `ConcurrentHashMap` (`listEtagCache`) | Full query URL + `devices.catalog_version` | Returns `304 Not Modified` when `catalog_version` and query params match; invalidated whenever `catalog_version` increments (`INDEX_SYNC_COMPLETE`, `UPLOAD_COMPLETE`). |
| **5. Agent Directory Cache** | Android Agent (`SafStorageAdapter.kt`) | In-Memory `ConcurrentHashMap` (`dirCache`) | Normalized `relativePath` | **45s** TTL (`DIR_CACHE_TTL_MS`); cleared on `CREATE_FOLDER`, `RENAME_FILE`, `MOVE_FILE`, `DELETE_FILE`, and `UPLOAD_COMPLETE`. |
| **6. Agent Disk Thumbnail Cache** | Android Agent (`SafStorageAdapter.kt`) | App Cache (`context.cacheDir/thumbs/`) | `SHA-256(volumeKey:relPath:lastModified:maxSize).jpg` | Content-addressed by `lastModified`; JPEG quality 72; pre-warmed for up to 60 media files after `INDEX_SYNC`. |
| **7. PWA App Shell Cache** | Web PWA (`frontend/public/sw.js`) | Browser Cache Storage (`cloudora-shell-v1`) | Static shell assets (`/`, `/index.html`, `/offline.html`, icons) | **Stale-while-revalidate** for static UI; **Network-first** for navigation with `/offline.html` fallback. **Explicitly bypasses** `/api/*`, `/ws/*`, and non-`GET` requests. |
| **8. Backup & Resume Ledger** | Android Client (`ClientPrefs.kt`) | `EncryptedSharedPreferences` | `transferKey` (32-char SHA-256) | `pending_upload_<key>` cleared on finish/4xx; `committed_files_ledger` capped at **2,000** entries. |

---

## 6. Database Schema (MongoDB)

Configured in `backend/src/db/mongo.js` (with an in-memory mock fallback when `USE_INMEMORY_DB=true`; a legacy PostgreSQL schema also exists in `backend/src/db/pool.js` but is not imported by `index.js`).

- `users`: `id`, `email` (unique), `display_name`, `password_hash` (Argon2id), `role` (`owner`|`user`), `totp_enabled`, `totp_secret_enc` (AES-256-GCM), `failed_login_attempts`, `locked_until`.
- `devices`: `id`, `user_id`, `device_name`, `token_hash` (Argon2id), `status` (`online`|`offline`|`revoked`), `agent_version`, `last_seen_at`, `last_sync_at`, `last_indexed_at`, `catalog_version`. (All `online` devices reset to `offline` on server boot).
- `storage_volumes`: `id` (`deviceId:volumeKey`), `device_id`, `volume_key`, `label`, `mount_path`, `status`, `writable`, `readable`, `total_bytes`, `used_bytes`, `available_bytes`, `adapter_type`.
- `pairing_codes`: `code` (`PC-XXXX-XXXX`), `user_id`, `device_name`, `expires_at`, `used_at`.
- `file_metadata_cache`: `id`, `device_id`, `volume_key`, `relative_path`, `parent_path`, `name`, `is_dir`, `size`, `modified_at`, `mime_category`, `cached_at`, `sync_id`.
- `file_thumbnails`: `id`, `device_id`, `volume_key`, `relative_path`, `mime_type`, `data_base64`, `updated_at`.
- `transfers`: `id`, `user_id`, `device_id`, `volume_key`, `direction` (`upload`|`download`), `file_name`, `relative_path`, `total_size`, `bytes_transferred`, `sha256`, `status` (`transferring`|`completed`|`failed`|`cancelled`), `error_message`.
- `shared_links`: `token`, `user_id`, `device_id`, `volume_key`, `relative_path_enc`, `file_name_enc`, `passcode_hash` (Argon2id), `max_downloads`, `download_count`, `expires_at`, `revoked_at`.
- `audit_logs`: `user_id`, `device_id`, `event_type`, `ip_address`, `details`, `created_at`.
- `sessions`: Managed by `connect-mongo` (7-day TTL).

---

## 7. Security & Encryption Design

1. **User Authentication & Lockout (`routes/auth.js`)**:
   - Passwords hashed with **Argon2id** (`memoryCost: 19456`, `timeCost: 2`, `parallelism: 1`).
   - Registration is locked after the first `owner` user is created (only an authenticated `owner` can add more users).
   - **Brute-force protection**: 5 failed logins trigger a **15-minute** account lockout (`423 Locked`).
   - **TOTP 2FA**: Optional 6-digit TOTP; secrets are encrypted at rest with AES-256-GCM (`cryptoBox.js`, key derived via `SHA-256("cloudora-box:" + SESSION_SECRET)`).
   - **Session Hygiene**: `req.session.regenerate()` on login; `/api/auth/logout-all` purges all MongoDB sessions for the user.
2. **HTTP & Transport Security (`index.js`, `middleware/`)**:
   - `helmet` with strict Content Security Policy (`defaultSrc: 'self'`, `connectSrc: 'self' ws: wss:`) and HSTS in production.
   - `csrfOriginGuard` on `/api/*` and WebSocket `Origin` header validation on `/ws/client` in production.
   - Rate limiters (`apiLimiter`, `authLimiter`, `pairingLimiter`).
3. **Encrypted File Sharing (`index.js`, `routes/files.js`)**:
   - Share link metadata (`relative_path`, `file_name`) is encrypted at rest using `encryptSecret()` (AES-256-GCM).
   - Passcodes are hashed with Argon2id.
   - When downloading in `encrypted` mode via `/api/share/:token/unlock`, the Relay streams an on-the-fly **AES-256-GCM** envelope with `scrypt` key derivation:
     `[5B "CLDR1" magic][16B salt][12B IV][AES-256-GCM ciphertext...][16B authTag]`.
4. **Device Credential Storage (`CredentialStore.kt`, `ClientPrefs.kt`)**:
   - Both Android apps store tokens, session cookies, and SAF URIs in `EncryptedSharedPreferences` backed by Android Keystore `MasterKey` (AES-256-GCM).
