# PocketCloud Architecture

## 1. High-Level Topology

```
[ Browser (Desktop / Mobile) ]
         |  HTTPS / WSS (One Public Render URL)
         v
[ Render Web Service (Node.js + Express + ws + React) ] <---> [ Render PostgreSQL ]
         ^  Outbound WSS (Persistent, Authenticated)
         |  (No router port forwarding or public home IP)
[ Redmi 9 Power (Termux + Node.js Storage Agent) ]
    ├── Volume 1: internal  -> /storage/emulated/0/PocketCloud (64 GB internal)
    └── Volume 2: microsd   -> /storage/<SD-UUID>/PocketCloud or SAF Helper (256 GB microSD)
```

## 2. Core Architectural Rules

1. **Redmi 9 Power is the ONLY authoritative source of original user files.**
2. **Render is a stateless streaming relay + metadata/auth control plane.** Render never stores original user files permanently (neither on Render ephemeral disk, S3, Firebase, nor Google Drive).
3. **Independent Storage Volumes:** `internal` and `microsd` are never merged or pooled. Every file operation explicitly specifies `(deviceId, volumeKey, relativePath)`. If `microsd` is unmounted or read-only, writes to `microsd` fail explicitly—never silently redirected to `internal`.
4. **PostgreSQL Metadata Only:** Stores `users`, `devices`, `storage_volumes`, `pairing_codes`, `file_metadata_cache`, `transfers`, `shared_links`, and `audit_logs`.

## 3. Component Breakdown

### Render Backend (`backend/`)
- **Express HTTP Server:** Serves built React SPA, Auth API, Device API, File Metadata/Operation API, Streaming Upload/Download endpoints, Share links, Health endpoint.
- **Agent WebSocket Hub (`/ws/agent`):** Accepts outbound WSS connections from paired Redmi devices, verifies Argon2id device tokens, tracks heartbeats (30s interval, 90s timeout), routes RPC requests (`LIST_FILES`, `CREATE_FOLDER`, `DELETE_FILE`, `RENAME_FILE`, `MOVE_FILE`, `GET_STORAGE_STATUS`), and relays bounded binary transfer chunks (`UPLOAD_CHUNK`, `DOWNLOAD_CHUNK`).
- **Client WebSocket Hub (`/ws/client`):** Authenticated browser connections receiving live `DEVICE_ONLINE`, `DEVICE_OFFLINE`, `STORAGE_STATUS_UPDATE`, and `UPLOAD_PROGRESS` events.

### Redmi Storage Agent (`android-storage-agent/`)
- **Lifecycle & Resilience:** PID lockfile prevents duplicate instances; `termux-wake-lock` + `Termux:Boot` script for reboot recovery; exponential backoff with jitter (`1s -> 60s`) on disconnect.
- **Storage Adapters:**
  - `internalStorage.js`: Termux shared storage (`~/storage/shared/PocketCloud`), real `fs.statfs()` capacity, directory creation, and file operations.
  - `microSdStorage.js`: Auto-discovers `/storage/<UUID>` or uses configured `MICROSD_STORAGE_PATH` / Android SAF helper (`SAF_HELPER_URL` or `rclone`/SAF bridge), explicitly probing read, write, mount, and permission status on every check.
- **Path & Transfer Engine:** Canonical `fs.realpathSync()` containment, filename sanitization, duplicate-safe naming, `.part` temporary staging, SHA-256 verification, and atomic `fs.rename()` finalization.
