# Cloudora — Complete System Architecture, Features, Cloud Roles & Data Flow Reference

> **Verified Reference Document** — Generated directly from source code in `backend/`, `frontend/`, `android-client/`, `android-agent/`, and `android-storage-agent/`. Every route, WebSocket message, database collection, cryptographic format, and cloud role rule documented below reflects the active codebase.

---

## Table of Contents
1. [System Overview & Component Inventory](#1-system-overview--component-inventory)
2. [Zero-Knowledge E2EE Security Model](#2-zero-knowledge-e2ee-security-model)
3. [Cloud Provider Roles, Quotas & Isolation Rules](#3-cloud-provider-roles-quotas--isolation-rules)
4. [Two-Way Data Flow Architecture & Exact Routing Hops](#4-two-way-data-flow-architecture--exact-routing-hops)
   - [4.1 Client -> Cloud Staging -> Agent Upload Flow](#41-client---cloud-staging---agent-upload-flow)
   - [4.2 Direct Proxy Upload & Chunked WS Tunnel (Fallback)](#42-direct-proxy-upload--chunked-ws-tunnel-fallback)
   - [4.3 Explicit Cloud LRU & Pin Important Persistence](#43-explicit-cloud-lru--pin-important-persistence)
   - [4.4 Client Download / Retrieval Waterfall (4 Tiers)](#44-client-download--retrieval-waterfall-4-tiers)
   - [4.5 Single-Flight Agent -> Retrieve Drive Upload & 404 Self-Healing](#45-single-flight-agent---retrieve-drive-upload--404-self-healing)
   - [4.6 Fast-Start Video Streaming (`video_cache` Head+Tail Split)](#46-fast-start-video-streaming-video_cache-headtail-split)
   - [4.7 Encrypted Thumbnail Sprite & Single-Thumb Pipeline](#47-encrypted-thumbnail-sprite--single-thumb-pipeline)
   - [4.8 Cascading Delete, Eviction & Flow Telemetry](#48-cascading-delete-eviction--flow-telemetry)
5. [HTTP API Reference (All Backend Routes)](#5-http-api-reference-all-backend-routes)
6. [WebSocket Protocol & Binary Framing (`/ws/agent` & `/ws/client`)](#6-websocket-protocol--binary-framing-wsagent--wsclient)
7. [Application Feature Matrix (Web, Android Client, Android Agent)](#7-application-feature-matrix-web-android-client-android-agent)
8. [MongoDB Collections, Indexes & Scheduled Timers](#8-mongodb-collections-indexes--scheduled-timers)

---

## 1. System Overview & Component Inventory

Cloudora is a **zero-knowledge, multi-cloud-assisted personal storage system**. User-owned storage lives primarily on an **Android Storage Agent** device (`internal` and `microsd` volumes inside `.cloudora-vault`) while multi-provider object storage (Google Drive pool + S3-compatible providers) acts as transient encrypted staging, durable cache, high-priority pin storage, fast-start video cache, and agent-to-client retrieval bridge—without the Render/Node control plane holding plaintext keys or file names, and with direct presigned/resumable cloud transfers keeping Render RAM/bandwidth overhead minimal (`MAX_HTTP_WRITE_BUFFER_BYTES = 8 MiB` for fallback WS HTTP streams).

| Component | Path | Stack / Runtime | Primary Responsibility |
| :--- | :--- | :--- | :--- |
| **Control Plane Backend** | `backend/` | Node.js ESM, Express, `ws`, MongoDB, optional Redis | Auth/2FA, device pairing, Mongo metadata index (`file_metadata_cache`), zero-knowledge E2EE key metadata/envelopes, multi-cloud role routing, WebSocket coordinator (`/ws/agent`, `/ws/client`), flow telemetry, cleanup schedulers. |
| **Web Client SPA / PWA** | `frontend/` | React, TypeScript, Vite, libsodium (`e2ee-v1/v2/v3`) | Browser E2EE encrypt/decrypt, chunked media playback, floating bottom-dock navigation, photos/collections/memories/highlights, search & built-in viewers for images/videos/audio/PDF/docs, WebRTC P2P + multi-cloud control UI. |
| **Android Client App** | `android-client/` | Kotlin, Jetpack Compose, OkHttp, Tink/XChaCha20-Poly1305 | Native Android client with hardware Keystore vault sealing, local `E2eeVideoStreamProxy` (`http://127.0.0.1` ExoPlayer seeking), `MediaCacheManager`, `VideoTranscoder`, `FolderBackupWorker`, Photos/Library/Collections/Memories/Search/Highlights UI. |
| **Android Storage Agent** | `android-agent/` | Kotlin, Jetpack Compose, `AgentForegroundService`, `TransferEngine`, WorkManager | Dedicated Always-On phone agent owning `internal` & `microsd` SAF vaults; authenticates via device token over `/ws/agent`, pulls `delivery_jobs`, serves on-demand `STAGE_TO_DRIVE` / `STAGE_TO_B2` / `GET_THUMBNAIL` / binary download streams, syncs index deltas, encrypts USB/local vault (`UsbVaultEncryptor`, `LocalVaultCrypto`). |
| **Termux / Node Storage Agent (Legacy)** | `android-storage-agent/` | Node.js (`ws`, `dotenv`) | Lightweight Termux/Node.js storage agent (`pocketcloud-android-agent`) for headless Linux/Android shell environments. |

```mermaid
flowchart LR
  subgraph Clients["User Clients (Zero-Knowledge E2EE)"]
    WC["Web SPA / PWA<br/>(frontend/)"]
    AC["Android Client<br/>(android-client/)"]
  end

  subgraph ControlPlane["Render Control Plane (Zero Plaintext)"]
    API["Express HTTP API<br/>(/api/*)"]
    WS["WebSocket Hubs<br/>(/ws/client & /ws/agent)"]
    DB[("MongoDB<br/>(file_metadata_cache, jobs, keys)")]
    RD[("Optional Redis<br/>(lock/coordinator)")]
  end

  subgraph CloudRoles["Multi-Cloud Role Pool (Ciphertext Only)"]
    GPOOL["Google Drive Pool<br/>(cloudora-vault, cloudora-thumbnails, cloudora-video-cache)"]
    S3POOL["S3-Compatible Pool<br/>(Tigris, DBByte, Filebase, Backblaze B2)"]
  end

  subgraph Agent["Storage Node (Plaintext Vault = Ciphertext .clde Blobs)"]
    AA["Android Agent / Termux Node<br/>(internal + microsd)"]
  end

  Clients <-->|"HTTPS / JSON + Direct Resumable/Presigned PUT/GET"| API
  Clients <-->|"WSS Control / Binary Fallback"| WS
  Clients <-->|"Direct Encrypted PUT / Range GET"| CloudRoles
  Clients <-.->|"WebRTC DataChannel / Tailscale LAN"| Agent
  Agent <-->|"WSS RPC + Binary Chunks"| WS
  Agent <-->|"Direct Resumable PUT / Stream GET"| CloudRoles
  API --- DB
  API --- RD
```

---

## 2. Zero-Knowledge E2EE Security Model

The backend never inspects plaintext filenames, paths, MIME types, thumbnails, or file contents on E2EE entries (`encryptionVersion === 'e2ee-v1'`, `'e2ee-v2'`, `'e2ee-v3'`). Every object stored on the agent (`<fileId>.clde`), in staging, in cloud caches, or in shared links is ciphertext wrapped by a **File Encryption Key (FEK)**.

### 2.1 Key Hierarchy (`backend/src/routes/encryption.js` & `keys.js`, `frontend/src/crypto/e2ee.ts`)
1. **Master Password -> Argon2id Key Derivation:** Never transmitted. Derives client-side unlock secrets for the **Vault Root Key (VRK)** / **Recovery Key**.
2. **Account / Vault / Device Envelopes:**
   - Stored as opaque encrypted blobs in `account_key_metadata`, `vault_key_metadata`, `device_key_metadata`, `vault_envelopes`, `device_keys`, and `recovery_envelopes`.
   - New devices enroll via `POST /api/keys/device/register` / `POST /api/encryption/device/enroll` and receive their wrapped vault envelope after approval (`POST /api/keys/device/approve` or QR challenge `POST /api/keys/pairing/qr-challenge`).
3. **Per-File Key (FEK):**
   - Each uploaded file generates a random 32-byte FEK, wrapped by the active Key Encryption Key / Vault Key (`wrappedFek`, `keyWrapNonce`, `keyVersion`, `vaultKeyVersion`, `vaultId`).
   - Metadata (`name`, `relativePath`, `mimeType`, `mimeCategory`, `size`, `modifiedAt`, `takenAt`, `width`, `height`, `durationMs`, `sha256`, `isScreenshot`, `parentId`, `extension`) is serialized and encrypted into `encryptedMeta` using the FEK.
4. **Ciphertext Versioning (`frontend/src/crypto/e2ee.ts`):**
   - **`e2ee-v1`**: Legacy whole-blob or libsodium `secretstream` single stream (`streamHeader`).
   - **`e2ee-v2`**: Frame-seekable random-access encryption with `1 MiB` (`1,048,576 B`) plaintext chunk frames (`frameSize`), `XChaCha20-Poly1305` (`24B` nonce + plaintext + `16B` auth tag = `40B` per-chunk overhead) enabling HTTP `Range` seeking for video/PDF/large files without downloading from offset 0.
   - **`e2ee-v3`**: Streaming encryption in `4 MiB` (`4,194,304 B`) chunks using libsodium `crypto_secretstream_xchacha20poly1305` (`17B` `ABYTES` overhead per chunk, `24B` `HEADERBYTES` stream header).
5. **Zero-Knowledge Share Links (`/api/files/share` & `/api/share/:token*`):**
   - When creating a link, the client re-wraps the file's FEK with a link-specific secret (URL fragment `#k=...`, never sent to the server). `ShareUnlockPage.tsx` fetches `GET /api/share/:token/info` and `GET /api/share/:token/ciphertext` (or `/api/share/:token`) and decrypts completely in-browser.

> **Server Enforcement Check:** `POST /api/transfers/upload` explicitly returns HTTP `400` (`"E2EE envelope required: plaintext uploads are forbidden"`) if `encryptionVersion !== 'e2ee-v1'` or `fileId`, `wrappedFek`, `streamHeader`, or `encryptedMeta` are missing. Similarly, `mapCacheRowToDto` omits `name`, `relativePath`, and `mimeCategory` whenever `encryption_version === 'e2ee-v1'`.

---

## 3. Cloud Provider Roles, Quotas & Isolation Rules

Managed in `backend/src/services/storage/StorageProviderRouter.js` and `backend/src/services/storage/GoogleDrivePoolProvider.js`.

### 3.1 Supported Providers & Default Budgets (`backend/src/config.js`)

| Provider Key | Pool Type | Default Size Limit | Request Budgets (Monthly / Daily) | Priority Defaults (`defaultPriority`) | Notes |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`gdrive`** | Google Drive OAuth Pool (1 or many linked accounts) | `15 GB` per account (`1.5 GB` reserved scratch, `13.5 GB` usable target) | Unlimited / Google Drive API limits | `10` (highest priority when connected) | Supports multiple accounts weighted by remaining free space (`analyzeDrivePoolForWrite`), with separate folders: `cloudora-vault`, `cloudora-thumbnails`, `cloudora-video-cache`. |
| **`tigris`** | S3-compatible (`TigrisStorageProvider`) | `4.5 GB` (`4.5 * 1024^3`) | `9,000` Class A / `90,000` Class B per month | `20` | Default mode: `staging`. |
| **`dbbyte`** | S3-compatible (`DbbyteStorageProvider`) | `4.5 GB` | `9,000` Class A / `90,000` Class B per month | `30` | Default mode: `staging`. |
| **`filebase`** | S3-compatible (`FilebaseStorageProvider`) | `4.5 GB` | Usage tracked (`storage_provider_usage`) | `40` | Default mode: `staging`. |
| **`b2_emergency`** | S3-compatible Backblaze B2 (`BackblazeB2EmergencyProvider`) | `9.5 GiB` (`9.5 * 1024^3`) | `800 MiB/day` emergency egress cap | `90` | Default mode: `emergency`; auto-blocks if `emergency` mode triggers on non-emergency routes unless allowed. |

### 3.2 All 7 Cloud Provider Roles (`VALID_PROVIDER_MODES`)

Every provider (S3 provider or individual Google Drive account) is assigned **exactly one role (`mode`)**, an integer **priority** (lower number = higher preference, tie-broken alphabetically/order), and a boolean `enabled` flag. **Role isolation is strict**: `selectCloudTargetForPurpose(userId, sizeBytes, purpose, options)` filters providers purely by the matching role(s) so a provider configured for one purpose is never polluted by another purpose unless explicitly allowed.

| Role Mode (`mode`) | Routing Purposes Permitted | Lifetime & Deletion Behaviour | Key Code Paths |
| :--- | :--- | :--- | :--- |
| **`staging`** | Client -> Cloud temporary upload staging (`staging` purpose) when delivering files to an offline or async agent. | **Ephemeral.** Automatically deleted immediately after agent `POST /api/delivery/jobs/:id/ack` verifies SHA-256 (or cleaned up after `retentionDays = 7` by `deliveryCleanup.js`). | `selectStagingProvider()`, `delivery.js` `POST /jobs`, `POST /jobs/:id/ack` |
| **`lru_cache`** | Normal cloud durability/LRU save (`lru_cache`) + upload staging when `selectStagingProvider` runs with Drive/S3 in `lru_cache`. Also usable for `POST /api/files/save-cloud-lru`. | **Persistent LRU.** Kept after agent `ack` (`storage_backend` kept as durable cache: `cloud_cache_provider` or `drive_file_id`). Evicted oldest-first (`evictOldestDriveObjects` / `evictOldestS3CacheObjects`) when quota fills. `pinned_important` entries are protected from LRU eviction. | `isDocInCloudLruStorage()`, `POST /api/files/save-cloud-lru`, `GoogleDrivePoolProvider.evictOldestDriveObjects()` |
| **`important_only`** | Dedicated storage **only** for files pinned as Important (`important` purpose via `PATCH /api/files/:entryId/pin` or `delivery.js` job with `pinnedImportant: true`). | **Permanent / Protected.** Exempt from normal LRU eviction and exempted from `agent_retrieve` 60-day idle pruning (`isDocInDedicatedImportantStorage()`). | `PATCH /api/files/:entryId/pin`, `pushDocToPermittedCloud(..., 'important')`, `selectCloudTargetForPurpose(..., 'important')` |
| **`video_cache`** | Fast-start video playback cache (`video_cache` purpose): stores split encrypted Head (`<= 64 MiB`) & Tail (`<= 16 MiB`) slices in `cloudora-video-cache` (Drive) or S3 object keys. Also serves as video-only fallback staging if needed when `purpose === 'video_cache'`. | **LRU / Capped.** Evicted oldest-first (`evictOldestVideoCacheObjects()`) when capacity is constrained; deleted recursively on file deletion (`DELETE /api/files`). | `POST /api/transfers/video-cache/headtail-init`, `GET /api/transfers/video-cache/stream-plan`, `POST /api/transfers/video-cache/stage-done` |
| **`agent_retrieve`** | Strictly scoped bridge for **Agent -> Cloud -> Client** retrieval when the client cannot reach the agent via LAN/Tailscale/WebRTC P2P (`resolveAgentRetrievePlan()`). **Upload staging & Pin Important are blocked from using `agent_retrieve` accounts** (`selectStagingProvider` and `important` ignore `agent_retrieve`). | **Auto-evicted & Idle-Pruned.** On quota pressure, `evictOldestDriveObjects` deletes `33%` of `limitBytes` of `agent_retrieve` items first (skipping `pinned_important`, `is_thumb_pack`, and `on_agent === false`). Server cron (`pruneUntouchedAgentRetrieveCache()`) prunes untouched items older than **60 days** (`60 * 86400s`, run every 6 hours) as long as `on_agent !== false`. | `resolveAgentRetrievePlan()`, `selectAgentRetrieveTarget()`, `POST /api/transfers/on-demand-stage`, `agentHub.js` `MSG.STAGE_TO_DRIVE` |
| **`emergency`** | Last-resort fallback (typically `b2_emergency`) **only** when Tier 1 staging providers are saturated/unavailable AND `allowEmergencyFallback: true` (or `b2_emergency` is explicitly targeted under daily `800 MiB` egress guard). | **Ephemeral fallback.** Cleaned up after agent `ack`. | `selectStagingProvider({ allowEmergencyFallback: true })`, `config.staging.b2EmergencyDailyEgressBudgetBytes` |
| **`disabled`** | Excluded from **all** routing, uploads, caches, and retrieval staging. Existing pointers fail safely or fall back to remaining enabled accounts / agent P2P / WS relay. | Manual purge or re-enable via Cloud Services UI (`DELETE /api/cloud/providers/:provider`, `POST /api/cloud/google-drive/accounts/:id/purge`). | `StorageProviderRouter.js` filter (`control.enabled !== false && mode !== 'disabled'`) |

> **Important Cross-Role Guarantees:**
> - **Priority Sorting Across Mixed Clouds:** `sortStagingCandidates()` and `selectCloudTargetForPurpose()` evaluate `priority` across *both* Google Drive accounts and S3 providers uniformly so lower priority numbers always win first.
> - **Google Drive Pool Selection (`analyzeDrivePoolForWrite`):** Within eligible Drive accounts for a given role, accounts are filtered by `role` & active OAuth token health, then picked either by explicit priority or most remaining headroom (`Math.max(limitBytes - usedBytes - reservedBytes, 0)`), preventing writes that would violate `reservedBytes` (`1.5 GB` default safety buffer).
> - **Agent Deletion Guard (`on_agent !== false`):** Cloud eviction and 60-day idle pruning **never** delete the last copy of a file (`on_agent === false`) if it no longer exists on the Android Agent.

---

## 4. Two-Way Data Flow Architecture & Exact Routing Hops

### 4.1 Client -> Cloud Staging -> Agent Upload Flow

Used whenever a user uploads a file from Web (`frontend`) or `android-client` (`POST /api/delivery/jobs` or batch `POST /api/delivery/jobs/initiate-batch`). Supports **offline agents** cleanly and keeps Render out of the byte path (`zeroRenderOnlineUploads`).

```mermaid
sequenceDiagram
  autonumber
  actor Client as Web / Android Client
  participant API as Backend (/api/delivery)
  participant Cloud as Staging / Important / LRU Cloud
  participant WS as /ws/agent (agentHub)
  participant Agent as Android Agent (TransferEngine)

  Client->>Client: Generate random FEK, encrypt chunks (e2ee-v2/v3), encryptMeta, SHA-256 plainSha256
  Client->>API: POST /api/delivery/jobs (idempotencyKey, pinnedImportant, allowEmergencyFallback, fileId)
  API->>API: selectStagingProvider() (or selectCloudTargetForPurpose 'important' if pinnedImportant)<br/>Logs flow: client_to_cloud
  alt Provider == Google Drive
    API->>Cloud: initiateDriveResumableUpload (strictLength: false, folder: cloudora-vault)
    API-->>Client: 201 { job, upload: { method: 'PUT', uploadUrl, directToCloud: true } }
    Client->>Cloud: Direct Resumable PUT encrypted ciphertext
  else Provider == S3 (Tigris / DBByte / Filebase / B2)
    API-->>Client: 201 { job, upload: { method: 'PUT'|'MULTIPART', presignedUrl|partUrls } }
    Client->>Cloud: Direct Presigned PUT / Multipart Upload (or PUT /api/delivery/jobs/:id/proxy-upload if CORS/fallback)
  end
  Client->>API: POST /api/delivery/jobs/:id/staged (totalSize, driveFileId, multipartParts)
  API->>API: Transition job -> STAGED / WAITING_FOR_AGENT, upsert file_metadata_cache
  alt Agent Online
    API->>WS: Push MSG.DELIVERY_AVAILABLE to Agent
  else Agent Offline
    Note over API,Agent: Queued in Mongo delivery_jobs;<br/>delivered automatically on next MSG.DEVICE_REGISTER or GET /api/delivery/jobs/pending
  end
  Agent->>API: GET /api/delivery/jobs/:id/download-url
  API-->>Agent: Signed GET URL (S3 presigned or /api/delivery/jobs/:id/drive-proxy or direct token)
  Agent->>Cloud: Download ciphertext & stream-write to .cloudora-vault/<fileId>.clde
  Agent->>Agent: Decrypt/verify frame tags or verify plainSha256 / integrityHash
  Agent->>API: POST /api/delivery/jobs/:id/ack (status: DELIVERED)
  API->>API: Record flow log (cloud_to_agent) & update file_metadata_cache (on_agent: true)
  alt Provider Mode == staging or emergency
    API->>Cloud: Delete ephemeral staging object (immediately cleans quota)
  else Provider Mode == lru_cache or important_only
    Note over API,Cloud: Keep cloud copy! Update cloud_cache_key / drive_file_id / pinned_important=true
  end
```

### 4.2 Direct Proxy Upload & Chunked WS Tunnel (Fallback)

If a client explicitly streams ciphertext to the backend when the agent is online and direct cloud upload is bypassed (`zeroRenderOnlineUploads === false`):
1. **Single-Stream Upload (`POST /api/transfers/upload`)**: Requires `encryptionVersion=e2ee-v1`, `fileId`, `wrappedFek`, `streamHeader`, `encryptedMeta`. Sends `MSG.UPLOAD_START`, chunks request body into binary WebSocket frames over `/ws/agent` (`encodeBinaryFrame(transferId, chunkIndex, buf)`), and awaits `MSG.UPLOAD_COMPLETE`.
2. **Resumable Chunk Upload (`POST /api/transfers/upload/init` -> `POST /api/transfers/upload/chunk` -> `POST /api/transfers/upload/finish`)**: Streams chunk-by-chunk over `/ws/agent` with monotonic `chunkIndex` validation.
3. **Proxy Upload Fallback (`PUT /api/delivery/jobs/:id/proxy-upload`)**: Streams request bytes through Render directly into Google Drive / S3 when direct CORS/resumable PUT fails on restrictive networks.

### 4.3 Explicit Cloud LRU & Pin Important Persistence

1. **Pinning Important (`PATCH /api/files/:entryId/pin`)**:
   - Updates `file_metadata_cache.pinned_important = true/false`.
   - If `pinnedImportant === true` and `isDocInDedicatedImportantStorage(doc)` is false: calls `pushDocToPermittedCloud(userId, doc, 'important')`.
   - **`pushDocToPermittedCloud` Deduplication**: Uses `activeStageFlights` (`${deviceId}:${volumeKey}:${fileId}`) so concurrent pin requests share one in-flight upload.
   - If the agent is online, backend triggers `MSG.STAGE_TO_DRIVE` / `MSG.STAGE_TO_B2` targeting the `important_only` provider and updates `cloud_cache_provider` / `drive_file_id` / `filebase_object_key`.
   - If the agent is offline, sets `pin_pending_stage: true` in `file_metadata_cache`; on the next `MSG.DEVICE_REGISTER` (`agentHub.js`), the backend automatically checks `pin_pending_stage: true` entries and dispatches staging tasks to the `important_only` cloud!
2. **Save to Cloud LRU (`POST /api/files/save-cloud-lru` & `POST /api/delivery/filebase/pin`)**:
   - Targets providers in `lru_cache` mode (`isDocInCloudLruStorage(doc)` check).
   - Protected against duplicate staging via single-flight `activeStageFlights`.
   - If offline, queues `fetch_when_online: true` or returns offline guidance; if on Filebase pin flow, inserts `pending_pins` consumed via `GET /api/delivery/filebase/pending-pins`.

### 4.4 Client Download / Retrieval Waterfall (4 Tiers)

Initiated by `GET /api/transfers/download` (streaming/download) and `POST /api/transfers/resolve-source` (source discovery for viewers/ExoPlayer/direct URLs):

```mermaid
flowchart TD
  REQ["Client requests file<br/>GET /api/transfers/download or POST /resolve-source"]
  T1{"Tier 1: Is file already cached<br/>in S3 / Google Drive / Staged Job?"}
  T1_CHECK["Probe Cloud Object (verify exists & not 404/410)"]
  T1_OK["Return direct presigned S3 GET or Drive Range Proxy<br/>Record flow: cloud_to_client"]
  T1_HEAL["404/410 Cloud Self-Heal:<br/>Clear stale drive_file_id / cloud_cache_key in Mongo"]
  T2{"Tier 2: Is WebRTC / Tailscale P2P<br/>available & reachable?"}
  T2_OK["WebRTC DataChannel / Tailscale LAN direct transfer<br/>(0 cloud egress, 0 Render traffic)"]
  T3{"Tier 3: Is Agent online &<br/>agent_retrieve cloud configured?"}
  T3_OK["Trigger Single-Flight On-Demand Stage<br/>Agent uploads once to agent_retrieve Drive -> Client downloads<br/>(Flow: agent_to_cloud -> cloud_to_client)"]
  T4["Tier 4: Render WS Binary Relay Fallback<br/>sendDeviceRpc(MSG.DOWNLOAD_START) -> stream WS frames -> HTTP pipe<br/>(Flow: agent_to_client_ws)"]

  REQ --> T1
  T1 -->|Pointer exists| T1_CHECK
  T1 -->|No pointer| T2
  T1_CHECK -->|200 OK| T1_OK
  T1_CHECK -->|404 / 410 Deleted in Cloud| T1_HEAL --> T2
  T2 -->|Yes| T2_OK
  T2 -->|No| T3
  T3 -->|Yes| T3_OK
  T3 -->|No| T4
```

### 4.5 Single-Flight Agent -> Retrieve Drive Upload & 404 Self-Healing

Critical invariant implemented across `backend/src/ws/agentHub.js`, `backend/src/routes/transfers.js`, `android-agent`, `android-client`, and `frontend`: **concurrent viewers or retries for the same file never upload it multiple times from the Android Agent to the Retrieve Drive.**

1. **Deduplication Gate (`activeStageFlights` in `agentHub.js`)**:
   - Keyed by `${userId}:${deviceId}:${volumeKey}:${fileId}` with a `STAGE_FLIGHT_TTL_MS = 180_000` (3 minutes) timeout guard.
   - Before sending `MSG.STAGE_TO_DRIVE` to the agent, `POST /api/transfers/on-demand-stage` inspects `file_metadata_cache`:
     - If `drive_file_id` (on an active `agent_retrieve` / `lru_cache` / `important_only` account) already exists and `forceRestage !== true`, it probes/verifies or returns `status: 'ready'` (`alreadyReady: true`) with **zero agent RPCs**.
     - If a deleted file is detected (`404` or `410` from Google Drive during probe, `download`, or `POST /api/transfers/on-demand-stage` with `forceRestage: true`), the backend atomically clears stale pointers (`drive_file_id`, `drive_account_id`, `drive_head_id`, `cloud_cache_key`, `filebase_object_key`, etc.) in `file_metadata_cache` and triggers **one** fresh single-flight upload from the agent (`missingOnCloud: true`).
     - If an active flight already exists for that key, all concurrent `POST /on-demand-stage` / `GET /on-demand-status` callers subscribe to the **same `flightId` / `promise`** instead of launching parallel uploads.
2. **Client-Side Deduplication**:
   - `frontend/src/utils/googleDriveClient.ts` & `frontend/src/utils/mediaDecrypt.ts` track `inFlightOnDemandStages` by file key.
   - `android-client` (`CloudApiClient.kt`, `E2eeVideoStreamProxy.kt`) deduplicates concurrent `onDemandStage` requests in a `ConcurrentHashMap<String, Deferred<OnDemandResult>>` so ExoPlayer pre-fetching multiple byte ranges waits on the single active stage.
3. **Agent Execution (`TransferEngine.kt` & `GoogleDriveTransferHelper.kt`)**:
   - Agent receives `MSG.STAGE_TO_DRIVE` (`requestId`, `driveAccountId`, `uploadUrl` resumable session, `folderId`).
   - Reads local encrypted `.cloudora-vault/<fileId>.clde` without re-encrypting, performs chunked Google Drive Resumable PUT, checks HTTP `200`/`201` (or resumes interrupted chunks via `Content-Range`), and emits `MSG.STAGE_TO_DRIVE_RESULT` (`driveFileId`, `sizeBytes`, `durationMs`).
   - Backend commits `drive_file_id` + `drive_account_id` to `file_metadata_cache`, broadcasts completion over `onDemandStageOutcomes` and `broadcastToUser`, and records `flow_logs` (`direction: 'agent_to_cloud'`, `stage: 'on_demand_stage'`).

### 4.6 Fast-Start Video Streaming (`video_cache` Head+Tail Split)

Long videos (e.g., MP4 with `moov` atom at the end) require fast access to the beginning and end of the file for instant scrubbing without waiting for a full 2 GB download:
- `POST /api/transfers/video-cache/headtail-init` (and `/b2/headtail-init`): Reserves upload coordinates on a `video_cache`-role Drive account (`cloudora-video-cache` folder) or S3 provider for:
  - **Head Slice**: up to `64 MiB` (`67,108,864 B`) from start of ciphertext (`drive_head_id` / `video_cache_file_id` / `video_cache_key`).
  - **Tail Slice**: up to `16 MiB` (`16,777,216 B`) from end of ciphertext (`drive_tail_id` / `video_cache_tail_key`).
  - Also supports **Sliding-Window fallback** in `POST /api/transfers/on-demand-stage` when full upload quota is tight or byte-range streaming only needs a 64 MB/16 MB window.
- `GET /api/transfers/video-cache/stream-plan` returns signed URLs / offsets so `frontend` (`mediaDecrypt.ts` + MSE/Blob) and `android-client` (`E2eeVideoStreamProxy.kt` + Media3 ExoPlayer) decrypt individual `e2ee-v2` `1 MiB` frames on demand.

### 4.7 Encrypted Thumbnail Sprite & Single-Thumb Pipeline

Optimized for 100,000+ media items without bloating MongoDB (`PUT /api/files/thumbnail`):
1. **Ticket Allocation (`POST /api/files/thumbnail/ticket`)**: Backend selects a healthy Google Drive account (`cloudora-thumbnails` folder) and returns an authenticated Drive resumable upload URL (`strictLength: false`).
2. **Packed Thumbnail Sprites (`packItems` + `thumbPackDriveId`)**: Android Agent batches up to 1,000 encrypted mini-thumbnails into a single sprite blob uploaded to Google Drive (`thumb_pack_drive_id`), then submits `thumbOffset` & `thumbLength` coordinates per `entryId` via `POST /api/files/thumbnail`. Marked `is_thumb_pack: true` + `pinned_important: true` in `file_metadata_cache` so LRU eviction ignores sprite packs.
3. **Single Encrypted Thumbnail (`driveThumbId`) or Legacy Fallback**: Single items upload to `drive_thumb_id` (or fall back to in-memory/Mongo `putThumbCache` if no Drive account is connected).
4. **Client Fetching (`GET /api/files/thumbnail` + `frontend/src/utils/thumbLoader.ts`)**:
   - Returns short-lived Drive Range URLs (or encrypted Base64 fallback).
   - `frontend` (`PhotoTile.tsx`, `SearchPage.tsx`) & `android-client` (`FileComponents.kt`, `SearchScreen.kt`) decrypt thumbnails client-side using the file's FEK; for Documents/PDF/Audio/APK/Archives without visual thumbnails, clients render crisp file-type badges/thumbnails (`.PDF`, `.DOCX`, `.ZIP`, `.APK`, etc.) and route clicks directly to built-in viewers (`PhotoViewerModal` with PDF iframe/blob/text/CSV/JSON/code viewer, Web/Android video & audio players).

### 4.8 Cascading Delete, Eviction & Flow Telemetry

- **Recursive Cascading Delete (`DELETE /api/files` in `backend/src/routes/files.js`)**:
  1. Walks all descendant folders/entries under `entryId` in `file_metadata_cache`.
  2. Deletes all associated **Google Drive objects**: main vault file (`drive_file_id`), thumbnail (`drive_thumb_id`), video cache (`video_cache_file_id`, `drive_head_id`, `drive_tail_id`).
  3. Deletes all associated **S3 objects**: LRU caches (`cloud_cache_key`, `filebase_object_key`), video caches (`video_cache_key`, `b2_head_key`, `b2_tail_key`).
  4. Removes matching `collection_items` & thumbnail cache entries.
  5. If the agent is online, sends `MSG.DELETE_FILE`; if offline, inserts tombstones into `pending_agent_deletes` so the agent wipes `.cloudora-vault/<fileId>.clde` immediately upon reconnect (`MSG.DEVICE_REGISTER`).
- **Quota & Idle Eviction (`GoogleDrivePoolProvider.js` & `StorageProviderRouter.js`)**:
  - `evictOldestDriveObjects`: Targets `agent_retrieve` (clears **33% of `limitBytes`** of oldest untouched entries first) and `lru_cache` / `video_cache`, strictly skipping `pinned_important`, `is_thumb_pack`, and `on_agent === false`.
  - `pruneUntouchedAgentRetrieveCache`: Background timer running every **6 hours** (`index.js`) removing `agent_retrieve` Drive objects whose `last_accessed_at` / `cached_at` is older than **60 days** (when `on_agent !== false`).
  - `runDeliveryCleanup`: Background timer running every **15 minutes** (`index.js`) expiring stale `delivery_jobs` past `retentionDays` (`7` days) and freeing their cloud staging objects.
- **Two-Way Flow Logger (`backend/src/services/flowLogger.js`)**:
  - Records capped ring buffer (`~250` latest events/user in `flow_logs`) for directions:
    - `client_to_cloud`: Client uploads to Staging / Important / Video Cache
    - `cloud_to_agent`: Agent pulls & ACKs staged file from Cloud
    - `agent_to_cloud`: Agent stages file on-demand to `agent_retrieve` / `important_only` / `video_cache`
    - `cloud_to_client`: Client downloads/streams directly from Cloud Cache
    - `agent_to_client_ws`: Render WebSocket binary fallback stream

---

## 5. HTTP API Reference (All Backend Routes)

All API endpoints live under `backend/src/routes/` and mount on `backend/src/index.js`.

### 5.1 Health & Public Zero-Knowledge Shares (`backend/src/index.js`, `routes/health.js`)
| Method & Path | Auth | Purpose |
| :--- | :--- | :--- |
| `GET /api/health` | Public | Server & MongoDB health check |
| `GET /api/share/:token` | Public | Download shared file metadata/stream |
| `GET /api/share/:token/info` | Public | Encrypted share metadata & wrapped FEK envelope |
| `GET /api/share/:token/ciphertext` | Public | Stream shared E2EE ciphertext blob |

### 5.2 Authentication & Security (`/api/auth` — `routes/auth.js`)
| Method & Path | Purpose |
| :--- | :--- |
| `GET /api/auth/setup-status` | Check whether initial owner account exists |
| `POST /api/auth/register` | Create account (Argon2id verifier/session init) |
| `POST /api/auth/login` | Session login (`cloudora.sid`, optional TOTP 2FA verification) |
| `POST /api/auth/logout` | Destroy current session |
| `POST /api/auth/logout-all` | Invalidate all sessions across devices |
| `GET /api/auth/me` | Return authenticated user profile & 2FA state |
| `POST /api/auth/2fa/setup` | Generate TOTP secret + QR payload |
| `POST /api/auth/2fa/verify` | Verify & activate TOTP 2FA |
| `POST /api/auth/2fa/disable` | Disable TOTP 2FA (verified) |
| `GET /api/auth/audit-logs` | List recent account security/login audit events (`audit_logs`) |

### 5.3 Multi-Cloud Services & Flow Logs (`/api/cloud` — `routes/cloud.js`)
| Method & Path | Purpose |
| :--- | :--- |
| `GET /api/cloud/overview` | Unified storage telemetry, quota limits, active roles/priorities across Drive & S3 providers |
| `POST /api/cloud/providers/:provider/connect` | Connect custom credentials (or system env) for `tigris`, `dbbyte`, `filebase`, `b2_emergency` |
| `PATCH /api/cloud/providers/:provider` | Update provider `mode` (`staging`/`lru_cache`/`important_only`/`video_cache`/`agent_retrieve`/`emergency`/`disabled`), `priority`, `enabled`, `limitBytes` |
| `DELETE /api/cloud/providers/:provider` | Disconnect / reset S3 provider config |
| `POST /api/cloud/providers/:provider/test` | Verify S3 provider bucket read/write connectivity |
| `POST /api/cloud/google-drive/oauth-app` | Save custom Google OAuth Client ID & sealed Client Secret |
| `GET /api/cloud/google-drive/auth-url` | Mint signed Google Drive OAuth URL (`HMAC-SHA256` state) |
| `GET /api/cloud/google-drive/callback` | Exchange OAuth authorization code and persist Drive account token |
| `POST /api/cloud/google-drive/connect-token` | Connect Drive account via token payload (agent/headless helper) |
| `PATCH /api/cloud/google-drive/accounts/:id` | Update Drive account `mode`, `priority`, `enabled`, `label`, `limitBytes` |
| `POST /api/cloud/google-drive/accounts/:id/refresh-quota` | Pull fresh Google Drive `storageQuota` from Drive API |
| `POST /api/cloud/google-drive/accounts/:id/evict` | Manually evict LRU/retrieve objects on Drive account |
| `POST /api/cloud/providers/:provider/purge` | Purge cached Cloudora objects on an S3 provider |
| `POST /api/cloud/google-drive/accounts/:id/purge` | Purge cached Cloudora files in Google Drive vault/cache folders |
| `DELETE /api/cloud/google-drive/accounts/:id` | Unlink Google Drive account |
| `GET /api/cloud/flow-logs` | Read real-time two-way data flow telemetry (`flow_logs`) |
| `DELETE /api/cloud/flow-logs` | Clear flow telemetry log history |

### 5.4 Device Pairing & Management (`/api/devices` — `routes/devices.js`)
| Method & Path | Purpose |
| :--- | :--- |
| `GET /api/devices/` | List paired storage devices, online status, volumes (`storage_volumes`), last heartbeat |
| `POST /api/devices/pair` | Generate time-limited pairing code (`pairing_codes`, 10m TTL) |
| `POST /api/devices/auto-pair` | Auto-pair agent device using authenticated user credentials |
| `POST /api/devices/complete-pairing` | Exchange pairing code for long-lived `device_token` (`SHA-256` hash stored) |
| `POST /api/devices/:id/refresh-storage` | RPC `GET_STORAGE_STATUS` over `/ws/agent` to update disk free/total |
| `POST /api/devices/:id/revoke` | Revoke device token & forcefully drop WS session |
| `DELETE /api/devices/:id` | Permanently delete device record |

### 5.5 Encrypted Delivery Jobs & Staging (`/api/delivery` — `routes/delivery.js`)
| Method & Path | Purpose |
| :--- | :--- |
| `GET /api/delivery/usage` | Detailed staging provider usage, Redis lock state, `retentionDays`, `zeroRenderOnlineUploads` |
| `POST /api/delivery/routing/primary` | Set `primaryProvider` (`gdrive`/`tigris`/`dbbyte`/`filebase`) and toggle `zeroRenderOnlineUploads` |
| `GET /api/delivery/jobs` | List latest 100 delivery jobs for user |
| `GET /api/delivery/jobs/pending` | Agent HTTP polling fallback for pending jobs targeting `deviceId` |
| `POST /api/delivery/jobs` | Idempotently create delivery job (`userId + idempotencyKey`) & return direct upload target |
| `PUT /api/delivery/jobs/:id/proxy-upload` | Fallback stream upload via backend when direct client->cloud PUT fails |
| `POST /api/delivery/jobs/:id/multipart-complete` | Complete S3 multipart staged upload |
| `POST /api/delivery/jobs/:id/staged` | Mark upload staged, upsert metadata into `file_metadata_cache`, notify agent via WS |
| `POST /api/delivery/jobs/:id/download-url` | Mint signed download URL (S3 presigned or Drive proxy/token) for agent retrieval |
| `GET /api/delivery/jobs/:id/drive-proxy` | Authenticated backend stream proxy for Google Drive job payload |
| `POST /api/delivery/jobs/:id/ack` | Agent marks job `DELIVERED` after SHA-256 verification; cleans staging or preserves cache per role |
| `POST /api/delivery/jobs/:id/fail` | Mark job `FAILED_RETRYABLE` or `FAILED_PERMANENT` |
| `POST /api/delivery/filebase/cache-init` | Initialize direct S3 LRU cache upload (Filebase/LRU role) |
| `PUT /api/delivery/filebase/proxy-upload` | Proxy stream upload for S3 LRU cache |
| `POST /api/delivery/filebase/cache-complete` | Commit S3 LRU cache object key in `file_metadata_cache` |
| `GET /api/delivery/filebase/cached` | List cached entries stored on S3 LRU cache |
| `POST /api/delivery/filebase/pin` | Queue pin-to-cache request for offline/online agent execution |
| `GET /api/delivery/filebase/pending-pins` | Poll pending S3 LRU pin tasks |
| `POST /api/delivery/filebase/download-url` | Mint presigned download URL for cached S3 item |
| `DELETE /api/delivery/filebase/cached/:deviceId/:volumeKey/:fileId` | Delete cached S3 item and clear pointer |
| `POST /api/delivery/jobs/initiate-batch` | Batch-create multi-file delivery jobs in one request |
| `POST /api/delivery/jobs/:id/ack-batch` | Batch-ACK delivered jobs from agent |
| `POST /api/delivery/cleanup` | Trigger immediate delivery staging cleanup sweep |

### 5.6 Zero-Knowledge Keys & Vault Envelopes (`/api/encryption` & `/api/keys`)
| Method & Path (`routes/encryption.js`) | Purpose |
| :--- | :--- |
| `POST /api/encryption/initialize` | Initialize account root/vault key metadata |
| `GET /api/encryption/metadata` | Retrieve current account, vault, and device key metadata |
| `POST /api/encryption/recovery/backup` | Store encrypted recovery key envelope |
| `POST /api/encryption/device/enroll` | Enroll public/wrapped key envelope for new client/agent device |
| `POST /api/encryption/device/revoke` | Revoke key envelope for compromised device |
| `GET /api/encryption/devices` | List enrolled device key metadata |
| `POST /api/encryption/vault/rotate` | Publish rotated Vault Key version & envelope |
| `POST /api/encryption/vault/retire` | Retire old vault key version |
| `POST /api/encryption/keys/rotate` | Rotate account/device key generation |
| `POST /api/encryption/file/rewrap` | Update re-wrapped `wrappedFek` after rotation |
| `POST /api/encryption/events` | Log client/agent security events (`security_events`) |

| Method & Path (`routes/keys.js`) | Purpose |
| :--- | :--- |
| `GET /api/keys/status` | Key setup status (`device_keys`, `vault_envelopes`, `recovery_envelopes`) |
| `POST /api/keys/device/register` | Register pending device public key for approval |
| `POST /api/keys/device/approve` | Approve pending device and upload wrapped vault envelope |
| `GET /api/keys/device/:deviceId/envelope` | Fetch wrapped vault envelope for approved device |
| `POST /api/keys/device/:deviceId/revoke` | Revoke device key access |
| `POST /api/keys/rotate` | Rotate vault envelope generation |
| `POST /api/keys/recovery` | Store recovery key backup |
| `GET /api/keys/recovery` | Fetch encrypted recovery envelope |
| `POST /api/keys/pairing/qr-challenge` | QR-based ephemeral pairing key challenge |

### 5.7 Files, Folders, Thumbnails, Pins & Shares (`/api/files` — `routes/files.js`)
| Method & Path | Purpose |
| :--- | :--- |
| `GET /api/files/list` | Paginated, ETag/catalogVersion-cached metadata list (`sinceCatalogVersion` incremental sync, optional `recursive`) |
| `POST /api/files/thumbnail/ticket` | Allocate Drive resumable ticket in `cloudora-thumbnails` for thumb or packed sprite |
| `POST /api/files/thumbnail` | Commit `thumbPackDriveId` sprite items, single `driveThumbId`, or Mongo fallback ciphertext thumb |
| `GET /api/files/thumbnail` | Return Drive signed range/download coordinates or fallback encrypted thumbnail |
| `GET /api/files/recent` | Latest non-directory files ordered by `modified_at` |
| `POST /api/files/folder` | Create encrypted virtual/vault folder entry (and sync to online agent) |
| `POST /api/files/e2ee/batch` | Batch upsert opaque E2EE metadata entries from agent (`INDEX_SYNC` / scanner) |
| `POST /api/files/save-cloud-lru` | Explicitly push file(s) to an enabled `lru_cache` cloud provider |
| `PATCH /api/files/:entryId/pin` | Toggle `pinned_important` & push to `important_only` provider (or queue `pin_pending_stage`) |
| `POST /api/files/rename` | Update encrypted metadata (`encryptedMeta`) & rename on agent |
| `POST /api/files/move` | Change `parent_id` & notify agent (`MOVE_FILE`) |
| `DELETE /api/files/` | Recursive cascading delete across `file_metadata_cache`, Drive (vault/thumb/video-cache), S3 caches, collections, and online/pending agent delete queue |
| `POST /api/files/share` | Create zero-knowledge `shared_links` token (optional expiry/download limit/re-wrapped FEK) |
| `GET /api/files/shares` | List active zero-knowledge share links |
| `DELETE /api/files/shares/:token` | Revoke share link |

### 5.8 Photos Timeline, Media Flags, Collections, Memories & Highlights (`/api/photos` — `routes/photos.js`)
| Method & Path | Purpose |
| :--- | :--- |
| `GET /api/photos/timeline` | Cursor-paginated timeline filterable by `kind` (`image`, `video`, `audio`, `document`, `other`), `month`, `favorite`, `archived`, `trashed`, `screenshots` |
| `GET /api/photos/timeline/months` | Aggregated monthly counts & section headers for fast timeline scrubbing |
| `POST /api/photos/backfill-kinds` | Re-infer `media_kind` (`image`/`video`/`audio`/`document`/`other`) and date buckets on indexed records |
| `PATCH /api/photos/:entryId/flags` | Set `isFavorite`, `isArchived`, `isDeleted` (soft-trash), `isScreenshot` |
| `POST /api/photos/batch-flags` | Bulk toggle flags across multiple `entryIds` |
| `POST /api/photos/restore` | Restore soft-deleted items (`is_deleted: false`) |
| `GET /api/photos/collections` | List user albums/collections (`collections`) |
| `POST /api/photos/collections` | Create album/collection |
| `PATCH /api/photos/collections/:id` | Rename album or set cover entry |
| `DELETE /api/photos/collections/:id` | Delete album (does not delete underlying files) |
| `GET /api/photos/collections/:id/items` | List media items inside a collection (`collection_items`) |
| `POST /api/photos/collections/:id/items` | Add `entryIds` to collection |
| `DELETE /api/photos/collections/:id/items` | Remove `entryIds` from collection |
| `GET /api/photos/memories` | Retrieve computed "On This Day" / curated memory cards (`memory_cache`) |
| `POST /api/photos/memories/refresh` | Recompute memories cache |
| `PATCH /api/photos/memories/prefs` | Update hidden dates/subjects preferences (`memory_prefs`) |
| `GET /api/photos/highlights/:year` | Retrieve/compute yearly photo & video highlight statistics (`yearly_summaries`) |

### 5.9 Transfers, On-Demand Staging, Video Cache & P2P (`/api/transfers` — `routes/transfers.js`)
| Method & Path | Purpose |
| :--- | :--- |
| `GET /api/transfers/` | List recent 50 direct transfer records |
| `POST /api/transfers/upload` | Single-stream E2EE WS tunnel upload (`agentHub` binary frames) |
| `POST /api/transfers/upload/init` | Initialize multi-chunk WS upload session |
| `POST /api/transfers/upload/chunk` | Stream single ciphertext chunk over WS tunnel |
| `POST /api/transfers/upload/finish` | Finalize multi-chunk WS upload & register entry |
| `GET /api/transfers/download` | Main 4-tier retrieval waterfall (Cloud Cache / Staged Job -> Agent Stage -> WS Binary Relay; self-heals on 404/410) |
| `GET /api/transfers/e2ee-meta` | Fetch wrapped FEK, cipher version, `frameSize`, `streamHeader`, `integrityHash` without downloading bytes |
| `GET /api/transfers/range` | Byte-range stream endpoint supporting `Range: bytes=start-end` over Drive, S3, or WS device relay |
| `POST /api/transfers/:id/cancel` | Cancel active transfer & clean up WS stream |
| `GET /api/transfers/b2/status` & `GET /api/transfers/video-cache/status` | Check presence/URLs of video cache or B2 objects for a file |
| `POST /api/transfers/b2/upload-init` | Initialize full B2/cloud fallback upload |
| `POST /api/transfers/b2/upload-complete` | Complete full B2/cloud fallback upload |
| `GET /api/transfers/b2/download-url` | Mint presigned download URL for B2/fallback object |
| `POST /api/transfers/b2/headtail-init` & `POST /api/transfers/video-cache/headtail-init` | Reserve Head (`<= 64 MiB`) + Tail (`<= 16 MiB`) upload slots on `video_cache` / B2 provider |
| `POST /api/transfers/b2/headtail-complete` & `POST /api/transfers/video-cache/headtail-complete` | Commit Head+Tail keys/Drive IDs in `file_metadata_cache` |
| `GET /api/transfers/b2/stream-plan` & `GET /api/transfers/video-cache/stream-plan` | Return fast-start Head/Tail playback URLs + byte spans |
| `POST /api/transfers/b2/stage-done` & `POST /api/transfers/video-cache/stage-done` | Agent completion callback for async Head+Tail/video staging |
| `POST /api/transfers/resolve-source` | Resolve optimal source (`cloud_direct`, `cloud_range_proxy`, `p2p_lan`, `agent_retrieve`, `ws_relay`) before client fetches bytes |
| `POST /api/transfers/on-demand-stage` | **Single-flight** Agent -> `agent_retrieve` upload trigger (`alreadyReady`, `forceRestage` 404 recovery, `STAGE_FLIGHT_TTL_MS = 180s`) |
| `GET /api/transfers/on-demand-status` | Poll status/URL of an active single-flight `requestId`/`flightId` |
| `POST /api/transfers/on-demand-complete` | Agent HTTP callback reporting staged `driveFileId` + size (complements WS `STAGE_TO_DRIVE_RESULT`) |
| `POST /api/transfers/p2p-signal` | Relay WebRTC SDP offer/answer/ICE candidates between Web/Android Client and Agent |

---

## 6. WebSocket Protocol & Binary Framing (`/ws/agent` & `/ws/client`)

Defined in `backend/src/ws/protocol.js`, `backend/src/ws/agentHub.js`, and `backend/src/ws/clientHub.js`.

### 6.1 Connection Endpoints & Lifecycle
- **`/ws/agent`**: Authenticated via `deviceId` + Bearer/handshake `device_token` (`SHA-256` verified). Sends `MSG.DEVICE_REGISTER`, maintained via `MSG.HEARTBEAT` (`heartbeatTimeoutMs = 90000` ms). On registration, `agentHub` automatically:
  1. Checks `pending_agent_deletes` and pushes cleanup `DELETE_FILE` tasks.
  2. Checks `file_metadata_cache` for `pin_pending_stage: true` and dispatches staging to `important_only` cloud.
  3. Checks pending `delivery_jobs` and emits `MSG.DELIVERY_AVAILABLE`.
  4. Broadcasts online state to connected user clients via `clientHub.broadcastToUser`.
- **`/ws/client`**: Authenticated via Express `cloudora.sid` session + `Origin` validation in `index.js`. Maintained via 30-second ping/pong heartbeat (`clientHub.js`). Receives real-time `delivery_job`, `device_status`, `on_demand_stage`, `p2p_signal`, and catalog update events.

### 6.2 Binary WebSocket Frame Format (`agentHub.js` & `Protocol.kt`)
Used for zero-copy streaming of encrypted file chunks between Agent and Backend (`UPLOAD_*` & `DOWNLOAD_*`):
```text
┌───────────────────────────┬──────────────────────────┬─────────────────────────────────────┐
│ Bytes 0..15 (16 Bytes)    │ Bytes 16..19 (4 Bytes)   │ Bytes 20..N                         │
│ transferId (UUID raw)     │ chunkIndex (UInt32 BE)   │ Encrypted Payload Chunk (Ciphertext)│
└───────────────────────────┴──────────────────────────┴─────────────────────────────────────┘
```

### 6.3 Complete `MSG` Control Types (`backend/src/ws/protocol.js` — 40 Messages)
- **Registration & Health:** `DEVICE_REGISTER`, `DEVICE_REGISTERED`, `HEARTBEAT`, `HEARTBEAT_ACK`, `STORAGE_STATUS`, `GET_STORAGE_STATUS`
- **File & Folder Operations:** `LIST_FILES`, `LIST_FILES_RESULT`, `CREATE_FOLDER`, `CREATE_FOLDER_RESULT`, `DELETE_FILE`, `DELETE_FILE_RESULT`, `RENAME_FILE`, `RENAME_FILE_RESULT`, `MOVE_FILE`, `MOVE_FILE_RESULT`, `GET_THUMBNAIL`, `GET_THUMBNAIL_RESULT`
- **WS Streaming Transfers:** `UPLOAD_START`, `UPLOAD_READY`, `UPLOAD_COMPLETE`, `UPLOAD_ERROR`, `UPLOAD_CANCEL`, `DOWNLOAD_START`, `DOWNLOAD_READY`, `DOWNLOAD_COMPLETE`, `DOWNLOAD_ERROR`, `DOWNLOAD_CANCEL`
- **Cloud Staging / B2 / Drive:** `STAGE_TO_B2`, `STAGE_TO_B2_RESULT`, `STAGE_TO_DRIVE`, `STAGE_TO_DRIVE_RESULT`, `DELIVERY_AVAILABLE`
- **WebRTC / LAN P2P Signaling:** `P2P_OFFER`, `P2P_ANSWER`, `P2P_ICE`, `P2P_LAN_HINT`
- **Incremental Index Sync:** `SYNC_INDEX`, `INDEX_SYNC_BATCH`, `INDEX_SYNC_COMPLETE`

Valid agent volumes (`VALID_VOLUMES`): `'internal'`, `'microsd'`.

---

## 7. Application Feature Matrix (Web, Android Client, Android Agent)

### 7.1 Web Client (`frontend/src/`)
- **Shell & Responsive Layout (`App.tsx`, `index.css`)**:
  - Bounded viewport flex shell (`100dvh`) with `.c-scroll-viewport` strictly above `.c-bottom-dock` (no content scrolls behind the dock).
  - Compact top bar (navigation back button, status indicator, Vault Lock status, Refresh, Theme toggle) with no top-bar search clutter.
  - **40% Max-Width Floating Glass Bottom Dock** (`max-width: 40%` on desktop, responsive pill on mobile) with frosted glass backdrop (`backdrop-filter: blur`), hosting primary tabs + Overflow "More" launcher + Command Palette (`Cmd/Ctrl+K`).
- **Pages (`frontend/src/pages/` — 15 Routes)**:
  - `PhotosTimelinePage.tsx`: Infinite-scroll media timeline grouped by month (`months` scrubber), favorites/archive/trash/screenshots toggles.
  - `LibraryPage.tsx`, `CollectionsPage.tsx`, `MemoriesPage.tsx`, `YearlyHighlightsPage.tsx`: Smart albums, curated memories, yearly stats.
  - `SearchPage.tsx`: Local in-memory E2EE metadata search across **all formats** (Photos, Videos, Audio, Documents, PDFs, Archives, Code/Other) with MIME/type chip filters, decrypted thumbnails for images/videos, crisp file-type tile icons for docs/PDF/other, and unified click-to-open viewer.
  - `FilesPage.tsx`: Hierarchical folder browser (`internal` / `microsd`), upload queue, Pin Important, Save to Cloud LRU, Rename/Move/Delete, 404 self-healing retry, Share link creator.
  - `CloudServicesPage.tsx`: Multi-account Google Drive OAuth wizard, S3 provider configuration (`tigris`/`dbbyte`/`filebase`/`b2_emergency`), role selector (`staging`/`lru_cache`/`important_only`/`video_cache`/`agent_retrieve`/`emergency`/`disabled`), priority ranking, quota meters, manual evict/purge, live Two-Way Flow Logger viewer.
  - `TransfersPage.tsx`, `SharesPage.tsx`, `ShareUnlockPage.tsx`, `DevicesPage.tsx`, `SettingsPage.tsx`, `DashboardPage.tsx`, `AuthPage.tsx`.
- **Built-In Decryption & Universal Viewers (`PhotoViewerModal.tsx`, `mediaDecrypt.ts`, `thumbLoader.ts`)**:
  - Automatic client-side E2EE decryption (`v1`/`v2`/`v3`) supporting images, streaming video, audio player, embedded PDF (`application/pdf` blob/iframe), plain text/Markdown/JSON/CSV/code preview, and one-click decrypted download for binary archives/Office docs.

### 7.2 Android Client (`android-client/app/src/`)
- **Native Jetpack Compose UI**: Aligned floating bottom dock & glassmorphism components (`GlassComponents.kt`, `CloudoraComponents.kt`, `FileComponents.kt`), `PhotosTimelineScreen`, `LibraryHubScreen`, `CollectionsScreen`, `MemoriesScreen`, `YearlyHighlightsScreen`, `SearchScreen` (supports all file formats including Docs/PDFs with file-type cards & external/in-app opener), `FullScreenMediaViewer`, `NativeCloudScreens`.
- **Native Engine & Storage**:
  - `E2eeCrypto.kt` + `KeystoreManager.kt`: Hardware-backed AES/XChaCha20-Poly1305 vault sealing.
  - `E2eeVideoStreamProxy.kt`: Localhost HTTP `127.0.0.1` decrypting proxy allowing Media3/ExoPlayer to seek instantaneously inside `e2ee-v2` files using HTTP `Range` + Head/Tail or single-flight Drive staging.
  - `CloudApiClient.kt`: Retrofit/OkHttp client with single-flight on-demand stage map & 404 self-healing fallback.
  - `FolderBackupWorker.kt` & `VideoTranscoder.kt`: Background encrypted camera/folder backup & optional H.264/HEVC transcoding before upload.

### 7.3 Android Storage Agent (`android-agent/app/src/`)
- **Aligned UI (`Screens.kt`, `LocalVaultScreen.kt`, `CloudoraComponents.kt`)**: Mirrors Client visual system (dark/light glassmorphism, device status, real-time storage gauge, transfer logs, vault PIN/USB controls).
- **Storage & Background Workers**:
  - `AgentForegroundService.kt`: Persistent `/ws/agent` connection manager, heartbeat sender, RPC dispatcher (`MSG.STAGE_TO_DRIVE`, `MSG.STAGE_TO_B2`, `MSG.DELIVERY_AVAILABLE`, `MSG.GET_THUMBNAIL`, `MSG.DELETE_FILE`).
  - `TransferEngine.kt` & `GoogleDriveTransferHelper.kt`: Direct Google Drive resumable upload/download without passing bytes through Render; SHA-256 verification; packed thumbnail sprite builder (`packItems`).
  - `SafStorageAdapter.kt`: Android Storage Access Framework adapter managing `.cloudora-vault` across `internal` and external `microsd`.
  - `LocalVaultCrypto.kt`, `UsbVaultEncryptor.kt`, `AgentKeySyncManager.kt`, `CredentialStore.kt`, `PathSanitizer.kt`: Local vault encryption, key sync, and strict path traversal protection.

---

## 8. MongoDB Collections, Indexes & Scheduled Timers

Defined in `backend/src/db/mongo.js` and `backend/src/index.js`.

### 8.1 Active Collections (`db/mongo.js`)
| Collection | Key Indexes / Purpose |
| :--- | :--- |
| `users` | `id` (unique), `username` (unique) — User accounts & Argon2id/TOTP 2FA state |
| `devices` | `id` (unique), `(user_id, last_seen_at)`, `token_hash` — Paired storage agents & `catalog_version` |
| `storage_volumes` | `(device_id, volume_key)` (unique) — `internal` / `microsd` capacity metrics |
| `pairing_codes` | `code_hash` (unique), TTL `expires_at` (`600s`) — Ephemeral device pairing tokens |
| `file_metadata_cache` | `id` (unique `${deviceId}:${volumeKey}:${entryId}`), `(device_id, volume_key, parent_id, modified_at)`, `(user_id, is_deleted, is_archived, taken_at)`, `(user_id, media_kind, taken_at)`, `(user_id, date_month)`, `(user_id, pin_pending_stage)`, `(user_id, fetch_when_online)` — Full encrypted index, cloud pointers, sprite coords & timeline metadata |
| `pending_agent_deletes` | `(device_id, created_at)` — Offline tombstone queue applied on agent reconnect |
| `collections` / `collection_items` | Albums (`(user_id, updated_at)`) and album membership (`(collection_id, entry_key)` unique) |
| `memory_prefs` / `memory_cache` / `yearly_summaries` | User memory settings, cached memory cards (`expires_at` TTL), yearly aggregate stats |
| `google_drive_accounts` | `(user_id, id)` — Connected Google OAuth Drive accounts, sealed tokens, `mode`, `priority`, `limit_bytes` |
| `cloud_provider_configs` | `(user_id, provider)` (unique) — Per-provider custom S3 credentials (sealed), `mode`, `priority`, `enabled` |
| `storage_provider_usage` | `id` (`routing:config` & monthly/daily usage counters for S3 Class A/B & B2 egress) |
| `delivery_jobs` | `id`, `(user_id, idempotency_key)` (unique), `(dest_device_id, status, created_at)`, `expires_at` — Async E2EE transfer job state machine |
| `transfers` | `id`, `(user_id, created_at)` — Direct WS tunnel & chunk transfer tracking |
| `shared_links` | `token` (unique) — Zero-knowledge link share records |
| `device_keys` / `vault_envelopes` / `recovery_envelopes` | E2EE key exchange & vault approval envelopes |
| `account_key_metadata` / `vault_key_metadata` / `device_key_metadata` | Cryptographic key rotation & version metadata |
| `audit_logs` / `security_events` / `flow_logs` | Security audit trail, E2EE key events, and two-way cloud/agent data flow ring logs (`(user_id, created_at)`) |
| `file_thumbnails` | Legacy fallback thumbnail table (`entry_id` unique; superseded at scale by Drive packed sprite sheets in `file_metadata_cache`) |

### 8.2 Delivery Job State Machine (`VALID_TRANSITIONS` in `routes/delivery.js`)
- `QUEUED_LOCAL` -> `WAITING_UPLOAD` -> `UPLOADING_TO_STAGING` -> `STAGED` -> `WAITING_FOR_AGENT` -> `AGENT_CONNECTED` -> `DELIVERING` -> `VERIFYING` -> `DELIVERED`
- Retryable & terminal error branches: `WAITING_FOR_STORAGE`, `FAILED_RETRYABLE`, `FAILED_PERMANENT`, `EXPIRED`.

### 8.3 Background Cleanup Timers (`backend/src/index.js`)
1. **`runDeliveryCleanup()` — Every 15 minutes (`900,000 ms`)**: Deletes expired `delivery_jobs` (`> 7 days` by default) and removes orphaned staging blobs in S3/Google Drive.
2. **`pruneUntouchedAgentRetrieveCache()` — Every 6 hours (`21,600,000 ms`, initial sweep after `60s`)**: Prunes Google Drive objects on `agent_retrieve`-mode accounts that have remained untouched for **60 days** while verified still present on the agent (`on_agent !== false`).
