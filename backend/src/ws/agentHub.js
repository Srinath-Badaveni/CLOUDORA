import crypto from 'crypto';
import argon2 from 'argon2';
import { WebSocketServer } from 'ws';
import { col } from '../db/mongo.js';
import { config } from '../config.js';
import { logAudit } from '../utils/audit.js';
import { recordFlowLog } from '../services/flowLogger.js';
import { redisCoordinator } from '../services/redisCoordinator.js';
import { deleteDriveFile, initiateDriveResumableUpload } from '../services/storage/GoogleDrivePoolProvider.js';
import { invalidateUserPhotoCaches } from '../services/photosService.js';
import {
  evictOldestS3CacheObjects,
  isDocInCloudLruStorage,
  isDocInDedicatedImportantStorage,
  selectCloudTargetForPurpose,
} from '../services/storage/StorageProviderRouter.js';
import { MSG, validateStorageVolumes } from './protocol.js';
import { broadcastToUser } from './clientHub.js';

const activeAgents = new Map();
const pendingRpcs = new Map();
const activeDownloads = new Map();
const onDemandStageOutcomes = new Map();
const STAGE_FLIGHT_TTL_MS = 180000;
const activeStageFlights = new Map();
const requestIdToFlightKey = new Map();

export function buildStageFlightKey({
  deviceId,
  volumeKey = 'internal',
  fileId,
  offset = 0,
  length = 0,
  purpose = 'retrieve',
}) {
  const bucket = purpose === 'important' ? 'important' : 'retrieve';
  return `${String(deviceId)}:${String(volumeKey || 'internal')}:${String(fileId)}:${Number(offset || 0)}:${Number(length || 0)}:${bucket}`;
}

export function clearStageFlight(flightKey) {
  const entry = activeStageFlights.get(flightKey);
  if (!entry) return;
  activeStageFlights.delete(flightKey);
  if (entry.requestId) {
    requestIdToFlightKey.delete(String(entry.requestId));
  }
}

export function completeStageFlightByRequestId(requestId) {
  if (!requestId) return;
  const fk = requestIdToFlightKey.get(String(requestId));
  if (fk) clearStageFlight(fk);
}

export function failStageFlightByRequestId(requestId) {
  completeStageFlightByRequestId(requestId);
}

export function isStageFlightActive(flightKey) {
  const existing = activeStageFlights.get(flightKey);
  if (!existing) return false;
  if (Date.now() - existing.createdAt >= STAGE_FLIGHT_TTL_MS) {
    clearStageFlight(flightKey);
    return false;
  }
  return true;
}

export async function runSingleFlightStage(flightKey, initFn) {
  const now = Date.now();
  const existing = activeStageFlights.get(flightKey);
  if (existing && now - existing.createdAt < STAGE_FLIGHT_TTL_MS) {
    const firstResult = await existing.promise;
    return firstResult && typeof firstResult === 'object'
      ? { ...firstResult, deduplicated: true }
      : { ok: true, deduplicated: true };
  }
  if (existing) {
    clearStageFlight(flightKey);
  }

  let flightEntry;
  const promise = (async () => {
    try {
      return await initFn({
        registerRequestId: (reqId, deviceId, userId = '') => {
          if (!reqId) return;
          const rid = String(reqId);
          flightEntry.requestId = rid;
          if (deviceId) flightEntry.deviceId = String(deviceId);
          if (userId) flightEntry.userId = String(userId);
          requestIdToFlightKey.set(rid, flightKey);
        },
        release: () => {
          if (activeStageFlights.get(flightKey) === flightEntry) {
            clearStageFlight(flightKey);
          }
        },
      });
    } catch (err) {
      if (activeStageFlights.get(flightKey) === flightEntry) {
        clearStageFlight(flightKey);
      }
      throw err;
    }
  })();

  flightEntry = {
    key: flightKey,
    createdAt: now,
    requestId: null,
    deviceId: '',
    userId: '',
    promise,
  };
  activeStageFlights.set(flightKey, flightEntry);
  return promise;
}

export function setOnDemandStageOutcome(requestId, outcome) {
  if (!requestId) return;
  onDemandStageOutcomes.set(String(requestId), { ...outcome, at: Date.now() });
  if (onDemandStageOutcomes.size > 300) {
    const cutoff = Date.now() - 10 * 60 * 1000;
    for (const [k, v] of onDemandStageOutcomes.entries()) {
      if ((v.at || 0) < cutoff) onDemandStageOutcomes.delete(k);
    }
  }
}

export function getOnDemandStageOutcome(requestId) {
  if (!requestId) return null;
  const entry = onDemandStageOutcomes.get(String(requestId));
  if (!entry) return null;
  if (Date.now() - (entry.at || 0) > 10 * 60 * 1000) {
    onDemandStageOutcomes.delete(String(requestId));
    return null;
  }
  return entry;
}

const RPC_RESPONSE_TYPES = new Set([
  MSG.FILE_LIST_RESULT,
  'CREATE_FOLDER_RESULT',
  'RENAME_FILE_RESULT',
  'MOVE_FILE_RESULT',
  'DELETE_FILE_RESULT',
  'UPLOAD_START_ACK',
  MSG.UPLOAD_COMPLETE,
  'TRANSFER_RESUME_RESULT',
  'TRANSFER_CANCEL_RESULT',
  'STAGE_TO_B2_RESULT',
  MSG.STAGE_TO_DRIVE_RESULT,
  MSG.DELIVERY_ACK,
  MSG.THUMBNAIL_RESULT,
]);

export function decodeBinaryFrame(rawBuffer) {
  if (!Buffer.isBuffer(rawBuffer) || rawBuffer.length < 4) {
    throw new Error('Malformed binary frame');
  }
  const headerLen = rawBuffer.readUInt32BE(0);
  if (headerLen <= 0 || 4 + headerLen > rawBuffer.length) {
    throw new Error('Invalid binary frame header length');
  }
  const header = JSON.parse(rawBuffer.subarray(4, 4 + headerLen).toString('utf8'));
  const payload = rawBuffer.subarray(4 + headerLen);
  return { header, payload };
}

export function encodeBinaryFrame(headerObj, chunkBuffer) {
  const headerBuf = Buffer.from(JSON.stringify(headerObj), 'utf8');
  const lenBuf = Buffer.allocUnsafe(4);
  lenBuf.writeUInt32BE(headerBuf.length, 0);
  return Buffer.concat([lenBuf, headerBuf, chunkBuffer]);
}

export function getConnectedDeviceCount() {
  return activeAgents.size;
}

export function getDevicePresence(deviceId) {
  const entry = activeAgents.get(deviceId);
  if (!entry) {
    return {
      connected: false,
      code: 'DEVICE_NOT_CONNECTED',
      reason: 'Device is offline',
      lastHeartbeatAt: null,
      connectedAt: null,
      connectionId: null,
    };
  }
  if (entry.ws.readyState !== 1) {
    return {
      connected: false,
      code: 'DEVICE_NOT_CONNECTED',
      reason: 'Device socket is not open',
      lastHeartbeatAt: new Date(entry.lastHeartbeatMs).toISOString(),
      connectedAt: new Date(entry.connectedAtMs).toISOString(),
      connectionId: entry.connectionId,
    };
  }
  if (Date.now() - entry.lastHeartbeatMs > config.heartbeatTimeoutMs) {
    return {
      connected: false,
      code: 'DEVICE_HEARTBEAT_TIMEOUT',
      reason: 'Device heartbeat timed out',
      lastHeartbeatAt: new Date(entry.lastHeartbeatMs).toISOString(),
      connectedAt: new Date(entry.connectedAtMs).toISOString(),
      connectionId: entry.connectionId,
    };
  }
  return {
    connected: true,
    code: 'ONLINE',
    reason: null,
    lastHeartbeatAt: new Date(entry.lastHeartbeatMs).toISOString(),
    connectedAt: new Date(entry.connectedAtMs).toISOString(),
    connectionId: entry.connectionId,
  };
}

export function getDeviceAgentPubKey(deviceId) {
  const entry = activeAgents.get(deviceId);
  return entry?.agentBoxPub || null;
}

export function getDeviceDirectEndpoints(deviceId) {
  const entry = activeAgents.get(deviceId);
  if (!entry) return { tailscaleIp: null, directUrl: null, directSecret: null };
  return {
    tailscaleIp: entry.tailscaleIp || null,
    directUrl: entry.directUrl || null,
    directSecret: entry.directSecret || null,
  };
}

export function sendDeviceNotification(deviceId, payload) {
  const entry = activeAgents.get(deviceId);
  if (!entry || entry.ws.readyState !== 1) return false;
  entry.ws.send(
    JSON.stringify({
      protocolVersion: '1.0',
      ...payload,
      deviceId,
      timestamp: new Date().toISOString(),
    })
  );
  return true;
}

export function isDeviceConnected(deviceId) {
  return getDevicePresence(deviceId).connected;
}

export function disconnectDevice(deviceId, reason = 'Device revoked') {
  const entry = activeAgents.get(deviceId);
  if (entry) {
    try { entry.ws.close(4003, reason); } catch { entry.ws.terminate(); }
    activeAgents.delete(deviceId);
  }
}

export function requestDeviceStorageStatus(deviceId) {
  const entry = activeAgents.get(deviceId);
  if (!entry || entry.ws.readyState !== 1) return false;
  entry.ws.send(
    JSON.stringify({
      protocolVersion: '1.0',
      type: MSG.GET_STORAGE_STATUS,
      requestId: crypto.randomUUID(),
      deviceId,
      timestamp: new Date().toISOString(),
    })
  );
  return true;
}

export function notifyDeviceDropSync(deviceId, accountId = '', transferId = '', manifest = null) {
  const entry = activeAgents.get(deviceId);
  if (!entry || entry.ws.readyState !== 1) return false;
  entry.ws.send(
    JSON.stringify({
      protocolVersion: '1.0',
      type: 'drop_sync_now',
      requestId: crypto.randomUUID(),
      deviceId,
      accountId: String(accountId || ''),
      transferId: String(transferId || ''),
      ...(manifest ? { manifest } : {}),
      timestamp: new Date().toISOString(),
    })
  );
  return true;
}

export function notifyUserPlaintextMode(userId, skipEncryption) {
  const uid = String(userId || '');
  if (!uid) return 0;
  let sent = 0;
  const payload = JSON.stringify({
    protocolVersion: '1.0',
    type: 'plaintext_mode_sync',
    skipEncryption: Boolean(skipEncryption),
    timestamp: new Date().toISOString(),
  });
  for (const entry of activeAgents.values()) {
    if (entry.userId === uid && entry.ws.readyState === 1) {
      entry.ws.send(payload);
      sent += 1;
    }
  }
  return sent;
}

export function requestDeviceIndexSync(deviceId, volumeKey = null) {
  const entry = activeAgents.get(deviceId);
  if (!entry || entry.ws.readyState !== 1) return false;
  const now = Date.now();
  if (entry.lastIndexSyncReqMs && now - entry.lastIndexSyncReqMs < 15000) {
    return false;
  }
  entry.lastIndexSyncReqMs = now;
  entry.ws.send(
    JSON.stringify({
      protocolVersion: '1.0',
      type: MSG.SYNC_INDEX,
      requestId: crypto.randomUUID(),
      deviceId,
      ...(volumeKey ? { volumeKey } : {}),
      timestamp: new Date().toISOString(),
    })
  );
  return true;
}

export function sendDeviceRpc(deviceId, payload, timeoutMs = 20000) {
  const entry = activeAgents.get(deviceId);
  if (!entry || entry.ws.readyState !== 1) {
    return Promise.reject(Object.assign(new Error('Device is offline'), { code: 'DEVICE_OFFLINE', status: 503 }));
  }

  const requestId = payload.requestId || crypto.randomUUID();
  const message = {
    protocolVersion: '1.0',
    ...payload,
    requestId,
    deviceId,
    timestamp: new Date().toISOString(),
  };

  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      pendingRpcs.delete(requestId);
      reject(Object.assign(new Error(`Device request timed out (${payload.type})`), { code: 'RPC_TIMEOUT', status: 504 }));
    }, timeoutMs);

    pendingRpcs.set(requestId, { resolve, reject, timer, deviceId });
    entry.ws.send(JSON.stringify(message));
  });
}

export async function sendBinaryToDevice(deviceId, frameBuffer) {
  const entry = activeAgents.get(deviceId);
  if (!entry || entry.ws.readyState !== 1) {
    throw Object.assign(new Error('Device is offline'), { code: 'DEVICE_OFFLINE', status: 503 });
  }
  while (entry.ws.bufferedAmount > 16 * 1024 * 1024 && entry.ws.readyState === 1) {
    await new Promise((r) => setTimeout(r, 25));
  }
  if (entry.ws.readyState !== 1) {
    throw Object.assign(new Error('Device disconnected during transfer'), { code: 'DEVICE_OFFLINE', status: 503 });
  }
  entry.ws.send(frameBuffer, { binary: true });
}

export function registerDownloadStream(transferId, deviceId, handlers) {
  activeDownloads.set(transferId, { ...handlers, deviceId });
}

export function unregisterDownloadStream(transferId) {
  activeDownloads.delete(transferId);
}

export function getActiveDownloadCount(deviceId = null) {
  if (!deviceId) return activeDownloads.size;
  let count = 0;
  for (const dl of activeDownloads.values()) {
    if (dl.deviceId === deviceId) count++;
  }
  return count;
}

async function persistStorageVolumes(deviceId, volumes) {
  const now = new Date();
  const volumesCol = await col('storage_volumes');
  const devicesCol = await col('devices');

  for (const vol of volumes) {
    const id = `${deviceId}:${vol.volumeKey}`;
    await volumesCol.updateOne(
      { id },
      {
        $set: {
          id,
          device_id: deviceId,
          volume_key: vol.volumeKey,
          label: vol.label,
          mount_path: vol.mountPath,
          status: vol.status,
          writable: vol.writable,
          readable: vol.readable,
          total_bytes: vol.totalBytes,
          used_bytes: vol.usedBytes,
          available_bytes: vol.availableBytes,
          adapter_type: vol.adapterType,
          details: vol.details || null,
          updated_at: now,
        },
      },
      { upsert: true }
    );
  }

  await devicesCol.updateOne({ id: deviceId }, { $set: { last_sync_at: now, last_seen_at: now } });
  return now;
}

async function markDeviceOffline(deviceId, userId, reason) {
  const now = new Date();
  for (const [reqId, pending] of pendingRpcs.entries()) {
    if (pending.deviceId === deviceId) {
      clearTimeout(pending.timer);
      pendingRpcs.delete(reqId);
      pending.reject(Object.assign(new Error(`Device went offline: ${reason}`), { code: 'DEVICE_OFFLINE', status: 503 }));
    }
  }
  for (const [tId, dl] of activeDownloads.entries()) {
    if (dl.deviceId === deviceId) {
      activeDownloads.delete(tId);
      dl.onError(new Error(`Device went offline: ${reason}`));
    }
  }

  try {
    const devicesCol = await col('devices');
    await devicesCol.updateOne(
      { id: deviceId, status: { $ne: 'revoked' } },
      { $set: { status: 'offline', last_seen_at: now } }
    );
    await redisCoordinator.setPresence(deviceId, false);
    if (userId) {
      broadcastToUser(userId, {
        type: MSG.DEVICE_OFFLINE,
        deviceId,
        reason,
        lastSeenAt: now.toISOString(),
      });
    }
    await logAudit({ userId, deviceId, eventType: 'DEVICE_OFFLINE', details: { reason } });
  } catch (err) {
    console.error('[AgentHub] Failed to mark device offline:', err.message);
  }
}

export function createAgentWss() {
  const wss = new WebSocketServer({ noServer: true, maxPayload: 16 * 1024 * 1024 });

  wss.on('connection', (ws, req) => {
    const connectionId = crypto.randomUUID();
    let authedDeviceId = null;
    let authedUserId = null;

    const authTimer = setTimeout(() => {
      if (!authedDeviceId) ws.close(4001, 'Registration timeout');
    }, 15000);

    ws.on('message', async (raw, isBinary) => {
      if (isBinary) {
        if (!authedDeviceId) {
          ws.close(4001, 'Not registered');
          return;
        }
        try {
          const { header, payload } = decodeBinaryFrame(Buffer.isBuffer(raw) ? raw : Buffer.from(raw));
          if (header.type === MSG.DOWNLOAD_CHUNK) {
            const dl = activeDownloads.get(header.transferId);
            if (dl) dl.onChunk(header, payload);
          }
        } catch (err) {
          console.error('[AgentHub] Binary frame error:', err.message);
        }
        return;
      }

      let msg;
      try {
        msg = JSON.parse(raw.toString('utf8'));
      } catch {
        ws.send(JSON.stringify({ type: MSG.ERROR, error: 'Invalid JSON payload' }));
        return;
      }

      if (!msg || typeof msg.type !== 'string') {
        ws.send(JSON.stringify({ type: MSG.ERROR, error: 'Missing message type' }));
        return;
      }

      if (msg.type === MSG.DEVICE_REGISTER) {
        const { requestId, deviceId, deviceToken, deviceName, agentVersion, volumes, agentBoxPub, tailscaleIp, directUrl } = msg;
        if (!deviceId || !deviceToken || typeof deviceId !== 'string' || typeof deviceToken !== 'string') {
          ws.send(JSON.stringify({ type: MSG.DEVICE_REGISTER_ACK, requestId, status: 'error', error: 'Missing deviceId or deviceToken' }));
          ws.close(4002, 'Invalid registration payload');
          return;
        }

        try {
          const devicesCol = await col('devices');
          const device = await devicesCol.findOne({ id: deviceId });

          if (!device) {
            await logAudit({ deviceId, eventType: 'DEVICE_AUTH_FAILED', ipAddress: req.socket?.remoteAddress, details: { reason: 'unknown_device' } });
            ws.send(JSON.stringify({ type: MSG.DEVICE_REGISTER_ACK, requestId, status: 'error', error: 'Unknown device' }));
            ws.close(4003, 'Unknown device');
            return;
          }

          if (device.status === 'revoked') {
            await logAudit({ userId: device.user_id, deviceId, eventType: 'DEVICE_AUTH_FAILED', ipAddress: req.socket?.remoteAddress, details: { reason: 'device_revoked' } });
            ws.send(JSON.stringify({ type: MSG.DEVICE_REGISTER_ACK, requestId, status: 'error', error: 'Device has been revoked' }));
            ws.close(4003, 'Device revoked');
            return;
          }

          const tokenValid = await argon2.verify(device.token_hash, deviceToken);
          if (!tokenValid) {
            await logAudit({ userId: device.user_id, deviceId, eventType: 'DEVICE_AUTH_FAILED', ipAddress: req.socket?.remoteAddress, details: { reason: 'invalid_token' } });
            ws.send(JSON.stringify({ type: MSG.DEVICE_REGISTER_ACK, requestId, status: 'error', error: 'Invalid device token' }));
            ws.close(4003, 'Invalid device token');
            return;
          }

          clearTimeout(authTimer);

          authedDeviceId = deviceId;
          authedUserId = device.user_id;

          const now = new Date();
          const nowMs = now.getTime();
          const safeName = device.device_name;
          const safeVersion =
            typeof agentVersion === 'string' ? agentVersion.slice(0, 32) : '1.0.0';

          await devicesCol.updateOne(
            { id: deviceId },
            { $set: { status: 'online', device_name: safeName, agent_version: safeVersion, last_seen_at: now } }
          );
          await redisCoordinator.setPresence(deviceId, true);

          const cleanDirectUrl = typeof directUrl === 'string' && directUrl.trim() ? directUrl.trim().slice(0, 256) : null;
          const directSecret = cleanDirectUrl ? crypto.randomBytes(32).toString('hex') : null;
          const existing = activeAgents.get(deviceId);
          activeAgents.set(deviceId, {
            connectionId,
            ws,
            userId: device.user_id,
            deviceName: safeName,
            agentVersion: safeVersion,
            agentBoxPub: typeof agentBoxPub === 'string' ? agentBoxPub.slice(0, 128) : null,
            tailscaleIp: typeof tailscaleIp === 'string' ? tailscaleIp.slice(0, 64) : null,
            directUrl: cleanDirectUrl,
            directSecret,
            connectedAtMs: nowMs,
            lastHeartbeatMs: nowMs,
            telemetry: null,
          });

          if (existing && existing.connectionId !== connectionId && existing.ws !== ws) {
            try {
              existing.ws.close(4000, 'Replaced by new agent connection');
            } catch {
              try { existing.ws.terminate(); } catch { /* ignore */ }
            }
          }

          await logAudit({ userId: device.user_id, deviceId, eventType: 'DEVICE_ONLINE', ipAddress: req.socket?.remoteAddress, details: { agentVersion: safeVersion } });

          const userRow = await (await col('users')).findOne({ id: device.user_id });
          ws.send(
            JSON.stringify({
              protocolVersion: '1.0',
              type: MSG.DEVICE_REGISTER_ACK,
              requestId,
              status: 'ok',
              deviceId,
              deviceName: safeName,
              heartbeatIntervalMs: 30000,
              serverTime: now.toISOString(),
              skipEncryption: Boolean(userRow?.skip_encryption),
              ...(directSecret ? { directSecret } : {}),
            })
          );

          broadcastToUser(device.user_id, {
            type: MSG.DEVICE_ONLINE,
            deviceId,
            deviceName: safeName,
            agentVersion: safeVersion,
            lastSeenAt: now.toISOString(),
          });

          // Flush any pending file deletions queued while this Agent was offline (chunked batch RPC)
          setImmediate(async () => {
            try {
              const pendingCol = await col('pending_agent_deletes');
              const pending = await pendingCol.find({ device_id: deviceId }).toArray();
              const BATCH_SZ = 200;
              for (let i = 0; i < pending.length; i += BATCH_SZ) {
                if (!isDeviceConnected(deviceId)) break;
                const chunk = pending.slice(i, i + BATCH_SZ);
                try {
                  await sendDeviceRpc(
                    deviceId,
                    {
                      type: MSG.DELETE_FILES_BATCH,
                      items: chunk.map((it) => ({
                        volumeKey: it.volume_key || 'internal',
                        path: it.path,
                        fileId: it.file_id || '',
                      })),
                    },
                    60000
                  );
                  await pendingCol.deleteMany({ id: { $in: chunk.map((c) => c.id) } });
                } catch {
                  // Fallback to single DELETE_FILE RPCs for legacy APKs that don't support DELETE_FILES_BATCH
                  for (const item of chunk) {
                    if (!isDeviceConnected(deviceId)) break;
                    try {
                      await sendDeviceRpc(deviceId, {
                        type: MSG.DELETE_FILE,
                        volumeKey: item.volume_key || 'internal',
                        path: item.path,
                        fileId: item.file_id || '',
                      });
                      await pendingCol.deleteOne({ id: item.id });
                    } catch {
                      // Keep in queue for next reconnect
                    }
                  }
                }
              }

              // Reconcile pending V3 delivery_jobs waiting for this Agent
              const jobsCol = await col('delivery_jobs');
              const twoMinAgo = new Date(Date.now() - 2 * 60 * 1000);
              const pendingJobs = await jobsCol
                .find({
                  dest_device_id: deviceId,
                  $or: [
                    { status: { $in: ['STAGED', 'WAITING_FOR_AGENT', 'AGENT_CONNECTED', 'FAILED_RETRYABLE'] } },
                    { status: 'DELIVERING', updated_at: { $lt: twoMinAgo } },
                  ],
                })
                .sort({ created_at: 1 })
                .limit(20)
                .toArray();
              for (const job of pendingJobs) {
                if (!isDeviceConnected(deviceId)) break;
                await jobsCol.updateOne(
                  { id: job.id },
                  { $set: { status: 'AGENT_CONNECTED', updated_at: new Date() } }
                );
                sendDeviceRpc(
                  deviceId,
                  {
                    type: MSG.DELIVERY_AVAILABLE,
                    jobId: job.id,
                    volumeKey: job.volume_key,
                    fileId: job.file_id,
                    provider: job.provider,
                  },
                  15000
                ).catch(() => {});
              }

              // Reconcile pending Pin Important or Save-to-Cloud-LRU files queued while Agent was offline
              const cacheCol = await col('file_metadata_cache');
              const queuedCloudDocs = await cacheCol
                .find({
                  device_id: deviceId,
                  $or: [
                    { pin_pending_stage: true },
                    { fetch_when_online: true },
                  ],
                })
                .limit(20)
                .toArray();
              for (const qDoc of queuedCloudDocs) {
                if (!isDeviceConnected(deviceId)) break;
                const purpose = qDoc.pin_pending_stage || qDoc.pinned_important ? 'important' : 'cache';
                if (purpose === 'important') {
                  const { hasDedicatedImportant, inDedicatedImportant } = await isDocInDedicatedImportantStorage(
                    device.user_id,
                    qDoc
                  );
                  const alreadyPinSafe = hasDedicatedImportant
                    ? inDedicatedImportant
                    : await isDocInCloudLruStorage(device.user_id, qDoc);
                  if (alreadyPinSafe) {
                    await cacheCol.updateOne(
                      { id: qDoc.id },
                      { $set: { pin_pending_stage: false, fetch_when_online: false } }
                    );
                    continue;
                  }
                } else {
                  const alreadyInLru = await isDocInCloudLruStorage(device.user_id, qDoc);
                  const { inDedicatedImportant } = await isDocInDedicatedImportantStorage(device.user_id, qDoc);
                  if (alreadyInLru || inDedicatedImportant) {
                    await cacheCol.updateOne({ id: qDoc.id }, { $set: { fetch_when_online: false } });
                    continue;
                  }
                }

                const tgt = await selectCloudTargetForPurpose({
                  userId: device.user_id,
                  encryptedSize: Number(qDoc.size || 0),
                  purpose,
                }).catch(() => ({ ok: false }));
                if (!tgt.ok) continue;
                const eid = String(qDoc.entry_id || qDoc.id);
                const vol = String(qDoc.volume_key || 'internal');
                const flightKey = buildStageFlightKey({
                  deviceId,
                  volumeKey: vol,
                  fileId: eid,
                  offset: 0,
                  length: 0,
                  purpose: purpose === 'important' ? 'important' : 'retrieve',
                });
                if (isStageFlightActive(flightKey)) continue;
                const reqId = crypto.randomUUID();
                const flowStage = purpose === 'important' ? 'pin_important' : 'save_to_cloud';
                const encHints = {
                  encryptionVersion: qDoc.encryption_version || '',
                  wrappedFek: qDoc.wrapped_fek || '',
                  keyVersion: qDoc.key_version || 1,
                  vaultId: qDoc.vault_id || '',
                  vaultKeyVersion: qDoc.vault_key_version || qDoc.key_version || 1,
                  keyWrapNonce: qDoc.key_wrap_nonce || '',
                  userId: String(device.user_id),
                };

                if (tgt.providerName === 'gdrive' && tgt.driveAccount) {
                  try {
                    await runSingleFlightStage(flightKey, async ({ registerRequestId, release }) => {
                      try {
                        const accLabel = tgt.driveAccount.email || tgt.driveAccount.label || tgt.driveAccount.id;
                        const sess = await initiateDriveResumableUpload({
                          accountDoc: tgt.driveAccount._doc,
                          fileName: `${eid}.clde3`,
                          sizeBytes: Number(qDoc.size || 0),
                        });
                        registerRequestId(reqId, deviceId, device.user_id);
                        setOnDemandStageOutcome(reqId, {
                          status: 'pending',
                          stage: flowStage,
                          provider: 'gdrive',
                          accountLabel: accLabel,
                          role: tgt.driveAccount.mode || (purpose === 'important' ? 'important_only' : 'lru_cache'),
                          fileId: eid,
                          fileName: eid,
                        });
                        const rpcRes = await sendDeviceRpc(
                          deviceId,
                          {
                            type: MSG.STAGE_TO_DRIVE_ON_DEMAND,
                            requestId: reqId,
                            uploadKind: 'gdrive',
                            provider: 'gdrive',
                            volumeKey: vol,
                            fileId: eid,
                            relativePath: qDoc.relative_path || `.cloudora-vault/${eid}.clde3`,
                            driveAccountId: sess.accountId,
                            sessionUri: sess.sessionUri,
                            accessToken: sess.accessToken,
                            offset: 0,
                            length: 0,
                            isSegmentedWindow: false,
                            ...encHints,
                          },
                          120000
                        );
                        if (rpcRes?.status === 'error') {
                          throw new Error(rpcRes.error || 'Google Drive upload failed on Agent');
                        }
                        return { ok: true, requestId: reqId };
                      } finally {
                        release();
                      }
                    });
                  } catch { /* keep flags for retry on next reconnect */ }
                } else if (tgt.provider) {
                  try {
                    await runSingleFlightStage(flightKey, async ({ registerRequestId, release }) => {
                      try {
                        await evictOldestS3CacheObjects(device.user_id, tgt.providerName, Number(qDoc.size || 0));
                        const keyPrefix = purpose === 'important' ? 'important' : 'cache';
                        const objectKey = `${keyPrefix}/${device.user_id}/${deviceId}/${eid.replace(/[^A-Za-z0-9_-]/g, '')}.clde`;
                        const uploadUrl = await tgt.provider.presignUpload({
                          objectKey,
                          expiresSec: 900,
                          contentLength: Number(qDoc.size || 0),
                        });
                        registerRequestId(reqId, deviceId, device.user_id);
                        setOnDemandStageOutcome(reqId, {
                          status: 'pending',
                          stage: flowStage,
                          provider: tgt.providerName,
                          accountLabel: tgt.providerName,
                          role: purpose === 'important' ? 'important_only' : 'lru_cache',
                          fileId: eid,
                          fileName: eid,
                        });
                        const rpcRes = await sendDeviceRpc(
                          deviceId,
                          {
                            type: MSG.STAGE_TO_DRIVE_ON_DEMAND,
                            requestId: reqId,
                            uploadKind: 's3',
                            provider: tgt.providerName,
                            objectKey,
                            uploadUrl,
                            volumeKey: vol,
                            fileId: eid,
                            relativePath: qDoc.relative_path || `.cloudora-vault/${eid}.clde3`,
                            offset: 0,
                            length: 0,
                            isSegmentedWindow: false,
                            ...encHints,
                          },
                          120000
                        );
                        if (rpcRes?.status === 'error') {
                          throw new Error(rpcRes.error || `${tgt.providerName} upload failed on Agent`);
                        }
                        return { ok: true, requestId: reqId };
                      } finally {
                        release();
                      }
                    });
                  } catch { /* keep flags for retry on next reconnect */ }
                }
              }
            } catch { /* ignore */ }
          });

          if (Array.isArray(volumes)) {
            const check = validateStorageVolumes(volumes);
            if (check.valid) {
              const syncAt = await persistStorageVolumes(deviceId, check.volumes);
              broadcastToUser(device.user_id, {
                type: MSG.STORAGE_STATUS_UPDATE,
                deviceId,
                volumes: check.volumes,
                lastSyncAt: syncAt.toISOString(),
              });
            }
          }
        } catch (err) {
          console.error('[AgentHub] DEVICE_REGISTER error:', err);
          ws.close(1011, 'Internal server error');
        }
        return;
      }

      if (!authedDeviceId) {
        ws.close(4001, 'Not registered');
        return;
      }

      const entry = activeAgents.get(authedDeviceId);
      if (entry) entry.lastHeartbeatMs = Date.now();

      if (msg.type === MSG.HEARTBEAT) {
        const now = new Date();
        if (entry) {
          entry.telemetry = {
            uptimeSec: msg.uptimeSec ?? null,
            battery: msg.battery ?? null,
          };
        }
        const devicesCol = await col('devices');
        await devicesCol.updateOne({ id: authedDeviceId }, { $set: { last_seen_at: now } });
        ws.send(
          JSON.stringify({
            protocolVersion: '1.0',
            type: MSG.HEARTBEAT_ACK,
            requestId: msg.requestId,
            serverTime: now.toISOString(),
          })
        );
        return;
      }

      if (msg.type === MSG.STORAGE_STATUS) {
        const check = validateStorageVolumes(msg.volumes);
        if (!check.valid) {
          ws.send(JSON.stringify({ type: MSG.ERROR, requestId: msg.requestId, error: check.error }));
          return;
        }
        const syncAt = await persistStorageVolumes(authedDeviceId, check.volumes);
        broadcastToUser(authedUserId, {
          type: MSG.STORAGE_STATUS_UPDATE,
          deviceId: authedDeviceId,
          volumes: check.volumes,
          lastSyncAt: syncAt.toISOString(),
        });
        return;
      }

      if (msg.type === MSG.UPLOAD_PROGRESS) {
        broadcastToUser(authedUserId, {
          type: MSG.UPLOAD_PROGRESS,
          deviceId: authedDeviceId,
          transferId: msg.transferId,
          bytesReceived: msg.bytesReceived,
          totalSize: msg.totalSize,
          status: msg.status,
        });
        return;
      }

      if (msg.type === MSG.DOWNLOAD_COMPLETE) {
        const dl = activeDownloads.get(msg.transferId);
        if (dl) {
          activeDownloads.delete(msg.transferId);
          if (msg.status === 'ok') dl.onComplete(msg);
          else dl.onError(new Error(msg.error || 'Download failed on device'));
        }
        return;
      }

      if (msg.type === MSG.P2P_ANSWER || msg.type === MSG.P2P_ICE_CANDIDATE || msg.type === MSG.STAGE_TO_DRIVE_READY) {
        broadcastToUser(authedUserId, {
          ...msg,
          deviceId: authedDeviceId,
        });
        return;
      }

      if (msg.type === MSG.INDEX_SYNC) {
        const volumeKey = msg.volumeKey;
        const syncId = typeof msg.syncId === 'string' ? msg.syncId : '';
        const batch = Array.isArray(msg.entries) ? msg.entries : [];
        if (['internal', 'microsd'].includes(volumeKey) && batch.length > 0) {
          const cacheCol = await col('file_metadata_cache');
          const e2eeDocs = await cacheCol
            .find(
              {
                device_id: authedDeviceId,
                volume_key: volumeKey,
                encryption_version: { $in: ['e2ee-v1', 'e2ee-v2', 'e2ee-v3'] },
              },
              { projection: { relative_path: 1 } }
            )
            .toArray();
          const e2eePaths = new Set(
            e2eeDocs.map((d) => String(d.relative_path || '').replace(/^\/+/, '')).filter(Boolean)
          );
          const now = new Date();
          const ops = [];
          for (const e of batch) {
            const rel = String(e.relativePath || '').replace(/^\/+/, '');
            // Never overwrite E2EE vault metadata or store plaintext names for .clde/.clde2/.clde3 objects
            if (rel.startsWith('.cloudora-vault/') || rel.endsWith('.clde') || rel.endsWith('.clde2') || rel.endsWith('.clde3')) {
              continue;
            }
            if (e2eePaths.has(rel)) {
              continue;
            }
            if (e.isDir && Array.from(e2eePaths).some((p) => p.startsWith(`${rel}/`))) {
              continue;
            }
            const parent = rel.includes('/') ? rel.slice(0, rel.lastIndexOf('/')) : '';
            const id = `${authedDeviceId}:${volumeKey}:${rel}`;
            ops.push({
              updateOne: {
                filter: { id },
                update: {
                  $set: {
                    id,
                    device_id: authedDeviceId,
                    volume_key: volumeKey,
                    entry_id: rel,
                    parent_id: parent || 'root',
                    relative_path: rel,
                    parent_path: parent,
                    name: String(e.name || ''),
                    is_dir: Boolean(e.isDir),
                    size: Number(e.size || 0),
                    modified_at: e.modifiedAt ? new Date(e.modifiedAt) : now,
                    mime_category: String(e.mimeCategory || 'file'),
                    encryption_version: 'legacy',
                    cached_at: now,
                    sync_id: syncId,
                  },
                },
                upsert: true,
              },
            });
          }
          if (ops.length > 0) {
            await cacheCol.bulkWrite(ops, { ordered: false });
          }
        }
        return;
      }

      if (msg.type === MSG.INDEX_SYNC_COMPLETE) {
        const volumeKey = msg.volumeKey;
        const syncId = typeof msg.syncId === 'string' ? msg.syncId : '';
        if (['internal', 'microsd'].includes(volumeKey) && syncId) {
          const cacheCol = await col('file_metadata_cache');
          const staleFilter = {
            device_id: authedDeviceId,
            volume_key: volumeKey,
            encryption_version: { $nin: ['e2ee-v1', 'e2ee-v2', 'e2ee-v3'] },
            storage_backend: { $ne: 'staged' },
            $or: [{ filebase_object_key: { $exists: false } }, { filebase_object_key: '' }],
            sync_id: { $ne: syncId },
          };
          const staleDocs = await cacheCol.find(staleFilter).toArray();
          if (staleDocs.length > 0) {
            const staleIds = staleDocs.map((d) => d.id);
            const staleEntryIds = staleDocs.map((d) => d.entry_id).filter(Boolean);
            const staleThumbKeys = new Set(staleIds);
            for (const d of staleDocs) {
              if (d.entry_id) staleThumbKeys.add(`${authedDeviceId}:${volumeKey}:${d.entry_id}`);
              if (d.relative_path) staleThumbKeys.add(`${authedDeviceId}:${volumeKey}:${String(d.relative_path).replace(/^\/+/, '')}`);
              if (d.drive_thumb_account_id && d.drive_thumb_id) {
                const drivesCol = await col('google_drive_accounts');
                const tAcc = await drivesCol.findOne({ id: d.drive_thumb_account_id, user_id: authedUserId });
                if (tAcc) await deleteDriveFile(tAcc, d.drive_thumb_id).catch(() => false);
              }
            }
            const thumbsCol = await col('file_thumbnails');
            await thumbsCol
              .deleteMany({
                $or: [
                  { id: { $in: Array.from(staleThumbKeys) } },
                  ...(staleEntryIds.length ? [{ device_id: authedDeviceId, entry_id: { $in: staleEntryIds } }] : []),
                ],
              })
              .catch(() => {});
            await cacheCol.deleteMany({ id: { $in: staleIds } });
            await invalidateUserPhotoCaches(authedUserId).catch(() => {});
          }
          const devicesCol = await col('devices');
          await devicesCol.updateOne(
            { id: authedDeviceId },
            {
              $set: { [`last_indexed_at.${volumeKey}`]: new Date() },
              $inc: { catalog_version: 1 },
            }
          );
          broadcastToUser(authedUserId, {
            type: 'CATALOG_UPDATED',
            deviceId: authedDeviceId,
            volumeKey,
          });
        }
        return;
      }

      if (msg.type === MSG.STAGE_TO_DRIVE_RESULT && msg.requestId) {
        if (msg.status === 'error') {
          failStageFlightByRequestId(msg.requestId);
          const prev = onDemandStageOutcomes.get(String(msg.requestId)) || {};
          const errMsg = String(msg.error || 'Agent cloud staging failed');
          setOnDemandStageOutcome(String(msg.requestId), {
            ...prev,
            status: 'error',
            error: errMsg,
          });
          broadcastToUser(authedUserId, {
            type: 'STAGE_TO_DRIVE_FAILED',
            requestId: msg.requestId,
            deviceId: authedDeviceId,
            error: errMsg,
          });
          recordFlowLog({
            userId: authedUserId,
            direction: 'agent_to_cloud',
            stage: prev.stage || 'on_demand_retrieve',
            provider: prev.provider || 'gdrive',
            accountLabel: prev.accountLabel || '',
            role: prev.role || 'agent_retrieve',
            deviceId: authedDeviceId,
            fileId: prev.fileId || '',
            fileName: prev.fileName || '',
            status: 'failed',
            detail: errMsg,
          }).catch(() => {});
        } else {
          completeStageFlightByRequestId(msg.requestId);
        }
      }

      if (RPC_RESPONSE_TYPES.has(msg.type) && msg.requestId) {
        if (msg.type === MSG.UPLOAD_COMPLETE && msg.status === 'ok') {
          col('devices')
            .then((devicesCol) => devicesCol.updateOne({ id: authedDeviceId }, { $inc: { catalog_version: 1 } }))
            .catch(() => {});
          broadcastToUser(authedUserId, {
            type: 'CATALOG_UPDATED',
            deviceId: authedDeviceId,
            volumeKey: msg.volumeKey || 'internal',
          });
        }
        const pending = pendingRpcs.get(msg.requestId);
        if (pending) {
          clearTimeout(pending.timer);
          pendingRpcs.delete(msg.requestId);
          pending.resolve(msg);
        }
      }
    });

    ws.on('close', async (_code, reasonBuf) => {
      clearTimeout(authTimer);
      if (authedDeviceId) {
        const current = activeAgents.get(authedDeviceId);
        if (current && current.connectionId === connectionId && current.ws === ws) {
          activeAgents.delete(authedDeviceId);
          for (const [fk, fEntry] of activeStageFlights.entries()) {
            if (fEntry.deviceId === authedDeviceId) {
              clearStageFlight(fk);
              if (fEntry.requestId) {
                const prev = onDemandStageOutcomes.get(fEntry.requestId) || {};
                const discErr = 'Agent disconnected before cloud upload finished';
                setOnDemandStageOutcome(fEntry.requestId, { ...prev, status: 'error', error: discErr });
                if (authedUserId) {
                  broadcastToUser(authedUserId, {
                    type: 'STAGE_TO_DRIVE_FAILED',
                    requestId: fEntry.requestId,
                    deviceId: authedDeviceId,
                    error: discErr,
                  });
                }
              }
            }
          }
          const reason = reasonBuf?.toString('utf8') || 'Connection closed';
          await markDeviceOffline(authedDeviceId, authedUserId, reason);
        }
      }
    });

    ws.on('error', () => {
      try { ws.terminate(); } catch { /* ignore */ }
    });
  });

  const watchdog = setInterval(async () => {
    const nowMs = Date.now();
    for (const [deviceId, entry] of activeAgents.entries()) {
      const stale = nowMs - entry.lastHeartbeatMs > config.heartbeatTimeoutMs;
      const closed = entry.ws.readyState !== 1;
      if (stale || closed) {
        const reason = stale ? 'Heartbeat timeout' : 'Socket closed';
        console.warn(`[AgentHub] Removing ${deviceId} (${reason})`);
        activeAgents.delete(deviceId);
        try { entry.ws.terminate(); } catch { /* ignore */ }
        await markDeviceOffline(deviceId, entry.userId, reason);
      }
    }
  }, 15000);
  if (typeof watchdog.unref === 'function') watchdog.unref();

  wss.on('close', () => clearInterval(watchdog));
  return wss;
}

export function closeAllAgents() {
  for (const entry of activeAgents.values()) {
    try { entry.ws.close(1001, 'Server restarting'); } catch { entry.ws.terminate(); }
  }
  activeAgents.clear();
}
