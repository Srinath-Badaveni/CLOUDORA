# PocketCloud — Native Android Integration Report

## 1. Existing Backend & Protocol Audit

After inspecting `backend/src/index.js`, `backend/src/routes/devices.js`, `backend/src/routes/files.js`, `backend/src/routes/transfers.js`, and `backend/src/ws/agentHub.js`, the existing Render relay already provides the complete HTTP + WebSocket contract required by a native Android agent:

| Capability | Endpoint / Message | Request / Payload | Response / Behavior |
|---|---|---|---|
| **Device Pairing** | `POST /api/devices/complete-pairing` | `{ code, deviceName }` | Returns `201` with `{ deviceId, deviceToken, deviceName }` (one-time code, 10m TTL, token hashed with Argon2id). |
| **Agent WebSocket** | `wss://<render-domain>/ws/agent` | Outbound TLS WebSocket | 15s auth window; `maxPayload = 16 MB`; heartbeat watchdog = `90s`. |
| **Registration** | `DEVICE_REGISTER` -> `DEVICE_REGISTER_ACK` | `{ protocolVersion: "1.0", requestId, deviceId, deviceToken, deviceName, agentVersion, volumes }` | Server verifies Argon2id `deviceToken`, marks device `online`, broadcasts `DEVICE_ONLINE` to React dashboard. |
| **Heartbeat** | `HEARTBEAT` -> `HEARTBEAT_ACK` | `{ requestId, deviceId, uptimeSec, battery: { percentage, temperature, status, health } }` | Sent every `30s`; updates `last_seen_at` in PostgreSQL. |
| **Storage Status** | `STORAGE_STATUS` / `GET_STORAGE_STATUS` | `{ requestId, deviceId, volumes: [...] }` | Validates independent `internal` and `microsd` volumes, persists to `storage_volumes`, broadcasts `STORAGE_STATUS_UPDATE`. |
| **File Operations** | `LIST_FILES`, `CREATE_FOLDER`, `RENAME_FILE`, `MOVE_FILE`, `DELETE_FILE` | JSON RPC with `requestId`, `volumeKey` (`internal` \| `microsd`), relative `path` | Agent executes via Android SAF `DocumentFile` and replies with `*_RESULT`. |
| **Chunked Transfers** | `UPLOAD_START`, binary `UPLOAD_CHUNK`, `UPLOAD_PROGRESS`, `UPLOAD_COMPLETE`, `DOWNLOAD_REQUEST`, binary `DOWNLOAD_CHUNK`, `DOWNLOAD_COMPLETE`, `TRANSFER_RESUME`, `TRANSFER_CANCEL` | Binary frames: `[4B BE headerLen][UTF-8 JSON header][chunk bytes]` | Bounded 4 MB chunks, per-chunk + full-file SHA-256 verification, `.part` staging + rename before `UPLOAD_COMPLETE`. |

## 2. Backend Compatibility Conclusion

- **Zero breaking changes** are required to `backend/` or `frontend/`.
- The native Android Kotlin agent (`com.pocketcloud.agent`) implements the exact same `v1.0` JSON + binary-frame protocol used by the Render relay.

## 3. Android Architecture & MIUI Compatibility Plan

- **Storage Access:** Uses Android Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE` + `takePersistableUriPermission`) separately for **Internal Storage** (`PocketCloud` folder) and **Portable microSD** (`PocketCloud` folder). Real write-probe (`createFile` + write + `delete`) verifies actual writability before reporting `writable`.
- **Background Execution:** Uses an Android **Foreground Service** (`foregroundServiceType="dataSync"`) with a persistent notification, `ConnectivityManager.NetworkCallback` for Wi-Fi transitions, exponential backoff + jitter reconnect, and `WorkManager` for periodic service-liveness checks. Clear UI warnings guide the user to set MIUI **Battery Saver = No restrictions** and enable **Autostart**.
- **Cloud Build:** GitHub Actions (`.github/workflows/android-apk.yml`) compiles Kotlin, runs unit tests & lint, and uploads `app-debug.apk` as a downloadable artifact—no Android Studio or local SDK needed on Windows.
