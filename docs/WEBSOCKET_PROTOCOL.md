# PocketCloud WebSocket Protocol (`v1`)

## 1. Envelope Format

Every JSON control message includes:
```json
{
  "protocolVersion": "1.0",
  "type": "OPERATION_NAME",
  "requestId": "uuid-v4",
  "deviceId": "redmi-xxxxxxxx",
  "timestamp": "2026-12-02T08:00:00.000Z"
}
```
Server-initiated requests also carry `userId` (authenticated user context) and `timeoutMs`.

## 2. Device Lifecycle & Telemetry

| Message | Direction | Purpose |
|---|---|---|
| `DEVICE_REGISTER` | Agent -> Server | Authenticate with `deviceId` + `deviceToken`, report `deviceName`, `agentVersion`, and initial `volumes`. |
| `DEVICE_REGISTER_ACK` | Server -> Agent | Confirms registration (`status: "ok" | "error"`), sets `heartbeatIntervalMs: 30000`. |
| `DEVICE_AUTH` | Agent -> Server | Explicit token re-verification / capability negotiation if requested. |
| `HEARTBEAT` | Agent -> Server | Sent every 30s with optional `uptimeSec`, `battery`, `networkType`. |
| `HEARTBEAT_ACK` | Server -> Agent | Confirms liveness and server timestamp. |
| `STORAGE_STATUS` | Agent -> Server | Reports independent `internal` and `microsd` volume capacities, mount state, `readable`, `writable`, `adapterType`. |
| `GET_STORAGE_STATUS` | Server -> Agent | Requests immediate live storage re-probe. |
| `DEVICE_ONLINE` | Server -> Client WS | Notifies dashboard that device is live & authenticated. |
| `DEVICE_OFFLINE` | Server -> Client WS | Notifies dashboard on socket close or 90s heartbeat timeout. |

## 3. File & Folder Operations

| Message | Direction | Key Fields |
|---|---|---|
| `LIST_FILES` | Server -> Agent | `volumeKey`, `path`, `search`, `sortBy`, `sortOrder`, `page`, `pageSize` |
| `FILE_LIST_RESULT` | Agent -> Server | `status`, `volumeKey`, `path`, `entries[]`, `totalCount`, `volumeStatus` |
| `CREATE_FOLDER` | Server -> Agent | `volumeKey`, `parentPath`, `name` |
| `RENAME_FILE` | Server -> Agent | `volumeKey`, `path`, `newName` |
| `MOVE_FILE` | Server -> Agent | `volumeKey`, `sourcePath`, `targetDirPath` |
| `DELETE_FILE` | Server -> Agent | `volumeKey`, `path` |

## 4. Chunked Streaming Transfers (4 MB / 8 MB)

Control messages are JSON; chunk payloads (`UPLOAD_CHUNK`, `DOWNLOAD_CHUNK`) use **binary WebSocket frames** with a compact JSON header prefixed by a 4-byte uint32 header length:

```
[4 bytes big-endian headerLen][UTF-8 JSON header][raw binary chunk bytes]
```

Binary frame header fields:
```json
{
  "protocolVersion": "1.0",
  "type": "UPLOAD_CHUNK | DOWNLOAD_CHUNK",
  "requestId": "uuid",
  "transferId": "uuid",
  "deviceId": "redmi-xxxxxxxx",
  "chunkIndex": 0,
  "offset": 0,
  "length": 4194304,
  "chunkSha256": "..."
}
```

Lifecycle messages:
- `UPLOAD_START` (Server -> Agent): `{ transferId, volumeKey, targetDir, fileName, totalSize, expectedSha256, chunkSize, overwritePolicy }`
- `UPLOAD_PROGRESS` (Agent -> Server -> Client WS): `{ transferId, bytesReceived, totalSize, status }`
- `UPLOAD_COMPLETE` (Server -> Agent -> Server): Server signals EOF; Agent verifies full-file SHA-256, atomically renames `.part` -> final file, and replies `UPLOAD_COMPLETE` (`status: "ok" | "error"`, `finalPath`, `sha256`). **Render never acknowledges upload success until Agent confirms physical finalization.**
- `DOWNLOAD_REQUEST` (Server -> Agent): `{ transferId, volumeKey, path, offset, chunkSize }`
- `DOWNLOAD_COMPLETE` (Agent -> Server): `{ transferId, status, totalSize, sha256 }`
- `TRANSFER_RESUME` (Server -> Agent): `{ transferId }` — Agent returns `bytesReceived` of existing `.part` file so upload resumes from offset.
- `TRANSFER_CANCEL` (Server -> Agent): `{ transferId }` — Agent aborts stream and deletes `.part` file.
