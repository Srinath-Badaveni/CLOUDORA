import crypto from 'crypto';
import { Router } from 'express';
import { config } from '../config.js';
import { col } from '../db/mongo.js';
import { requireAuth, requireAuthOrAgentDevice } from '../middleware/auth.js';
import { deleteB2Object, isB2Configured, presignB2Url } from '../services/b2Storage.js';
import { BackblazeB2EmergencyProvider } from '../services/storage/BackblazeB2EmergencyProvider.js';
import { DbbyteStorageProvider } from '../services/storage/DbbyteStorageProvider.js';
import { FilebaseStorageProvider } from '../services/storage/FilebaseStorageProvider.js';
import {
  canPickDriveAccountForWrite,
  deleteDriveFile,
  initiateDriveResumableUpload,
  mintDriveDownloadTicket,
  pickDriveAccountForWrite,
} from '../services/storage/GoogleDrivePoolProvider.js';
import {
  canStageAgentRetrieve,
  evictOldestS3CacheObjects,
  evictOldestVideoCacheObjects,
  getEnabledProviderForUser,
  getProviderInstanceForUser,
  getUserB2RuntimeConfig,
  getUserProviderControlMap,
  getUserVideoCacheConfig,
  selectAgentRetrieveTarget,
  selectVideoCacheTarget,
} from '../services/storage/StorageProviderRouter.js';
import { TigrisStorageProvider } from '../services/storage/TigrisStorageProvider.js';
import {
  extractDateBuckets,
  inferMediaKind,
  invalidateUserPhotoCaches,
  sanitizeCaptureDate,
} from '../services/photosService.js';
import { recordFlowLog } from '../services/flowLogger.js';
import { logAudit } from '../utils/audit.js';
import { recordActivityEvent } from '../services/intelligence/activityService.js';
import {
  buildStageFlightKey,
  completeStageFlightByRequestId,
  encodeBinaryFrame,
  failStageFlightByRequestId,
  getActiveDownloadCount,
  getDeviceAgentPubKey,
  getDeviceDirectEndpoints,
  getDevicePresence,
  getOnDemandStageOutcome,
  isDeviceConnected,
  runSingleFlightStage,
  setOnDemandStageOutcome,
  registerDownloadStream,
  sendBinaryToDevice,
  sendDeviceNotification,
  sendDeviceRpc,
  unregisterDownloadStream,
} from '../ws/agentHub.js';
import { broadcastToUser } from '../ws/clientHub.js';
import { MSG } from '../ws/protocol.js';

const router = Router();
// 4 MiB plaintext chunk + 17B crypto_secretstream_xchacha20poly1305 overhead = 4,194,321 bytes
const CHUNK_SIZE = 4 * 1024 * 1024 + 17;
const MAX_CONCURRENT_DOWNLOADS_PER_DEVICE = parseInt(process.env.MAX_DOWNLOADS_PER_DEVICE || '3', 10);
const MAX_CONCURRENT_DOWNLOADS_TOTAL = parseInt(process.env.MAX_DOWNLOADS_TOTAL || '8', 10);
const TRANSFER_IDLE_TIMEOUT_MS = parseInt(process.env.TRANSFER_IDLE_TIMEOUT_MS || '45000', 10);
const MAX_HTTP_WRITE_BUFFER_BYTES = 8 * 1024 * 1024; // 8 MiB cap per stream for 512 MB Render Free

function renderRelayDenied(sizeBytes) {
  return (
    config.maxRenderFileRelayBytes === 0 ||
    sizeBytes === undefined ||
    sizeBytes === null ||
    !Number.isFinite(Number(sizeBytes)) ||
    Number(sizeBytes) <= 0 ||
    Number(sizeBytes) > config.maxRenderFileRelayBytes
  );
}

function renderRelayDeniedResponse(res) {
  return res.status(409).json({
    error: 'File relay through the application server is disabled. Use a direct provider URL or stage the file to cloud storage.',
    code: 'DIRECT_TRANSFER_REQUIRED',
  });
}

function getCloudCacheRole(doc) {
  if (doc?.cloud_cache_role) return doc.cloud_cache_role;
  if (doc?.pinned_important) return 'important_only';
  const key = String(doc?.cloud_cache_key || doc?.filebase_object_key || '');
  if (key.startsWith('retrieve/')) return 'agent_retrieve';
  if (key.startsWith('important/')) return 'important_only';
  return 'lru_cache';
}

function getDeliveryJobRole(job) {
  if (job?.provider_role) return job.provider_role;
  if (job?.pinned_important) return 'important_only';
  return job?.provider === 'b2_emergency' ? 'emergency' : 'staging';
}

router.get('/', requireAuth, async (req, res) => {
  try {
    const transfersCol = await col('transfers');
    const transfers = await transfersCol
      .find({ user_id: req.session.userId })
      .sort({ created_at: -1 })
      .limit(50)
      .toArray();
    return res.json({ transfers });
  } catch {
    return res.status(500).json({ error: 'Failed to load transfers' });
  }
});

// Single-stream E2EE upload endpoint (ciphertext only)
router.post('/upload', requireAuth, async (req, res) => {
  const deviceId = String(req.query.deviceId || '');
  const volumeKey = String(req.query.volumeKey || 'internal');
  const fileId = String(req.query.fileId || '');
  const parentId = String(req.query.parentId || 'root');
  const encryptionVersion = String(req.query.encryptionVersion || req.headers['x-cloudora-e2ee'] || '');
  const wrappedFek = String(req.headers['x-cloudora-wrapped-fek'] || req.query.wrappedFek || '');
  const streamHeader = String(req.headers['x-cloudora-stream-header'] || req.query.streamHeader || '');
  const encryptedMeta = String(req.headers['x-cloudora-encrypted-meta'] || req.query.encryptedMeta || '');
  const keyVersion = Number(req.headers['x-cloudora-key-version'] || req.query.keyVersion || 1);
  const totalSize = Number(req.headers['content-length'] || req.query.totalSize || 0);
  if (renderRelayDenied(totalSize)) return renderRelayDeniedResponse(res);
  const expectedSha256 = req.query.sha256 ? String(req.query.sha256).toLowerCase() : null;

  if (!deviceId || !['internal', 'microsd'].includes(volumeKey)) {
    return res.status(400).json({ error: 'Valid deviceId and volumeKey are required' });
  }
  if (encryptionVersion !== 'e2ee-v1' || !fileId || !wrappedFek || !streamHeader || !encryptedMeta) {
    return res.status(400).json({ error: 'E2EE envelope required: plaintext uploads are forbidden' });
  }
  if (!/^[a-zA-Z0-9_-]{8,128}$/.test(fileId)) {
    return res.status(400).json({ error: 'Invalid opaque fileId' });
  }

  const devicesCol = await col('devices');
  const own = await devicesCol.findOne({ id: deviceId, user_id: req.session.userId });
  if (!own) return res.status(404).json({ error: 'Device not found' });
  if (own.status === 'revoked') return res.status(403).json({ error: 'Device revoked' });
  if (!isDeviceConnected(deviceId)) return res.status(503).json({ error: 'Device is offline' });

  const transferId = crypto.randomUUID();
  const opaqueStorageName = `${fileId}.clde`;
  const transfersCol = await col('transfers');
  await transfersCol.insertOne({
    id: transferId,
    user_id: req.session.userId,
    device_id: deviceId,
    volume_key: volumeKey,
    direction: 'upload',
    file_id: fileId,
    parent_id: parentId,
    encryption_version: 'e2ee-v1',
    key_version: keyVersion,
    wrapped_fek: wrappedFek,
    stream_header: streamHeader,
    encrypted_meta: encryptedMeta,
    total_size: totalSize,
    bytes_transferred: 0,
    sha256: null,
    status: 'transferring',
    error_message: null,
    created_at: new Date(),
    updated_at: new Date(),
  });

  try {
    const startAck = await sendDeviceRpc(deviceId, {
      type: MSG.UPLOAD_START,
      transferId,
      volumeKey,
      targetDir: '.cloudora-vault',
      fileName: opaqueStorageName,
      fileId: String(fileId),
      encryptionVersion: 'e2ee-v1',
      keyVersion: Number(keyVersion),
      wrappedFek: String(wrappedFek),
      streamHeader: String(streamHeader || ''),
      encryptedMeta: String(encryptedMeta),
      totalSize,
      expectedSha256,
      chunkSize: CHUNK_SIZE,
    });

    if (startAck.status !== 'ok') {
      throw new Error(startAck.error || 'Device rejected upload start');
    }

    let offset = 0;
    let chunkIndex = 0;
    let bufferAcc = Buffer.alloc(0);

    const flushChunk = async (buf) => {
      if (buf.length === 0) return;
      const chunkSha256 = crypto.createHash('sha256').update(buf).digest('hex');
      const frame = encodeBinaryFrame(
        {
          protocolVersion: '1.0',
          type: MSG.UPLOAD_CHUNK,
          requestId: crypto.randomUUID(),
          transferId,
          deviceId,
          chunkIndex,
          offset,
          length: buf.length,
          chunkSha256,
        },
        buf
      );
      await sendBinaryToDevice(deviceId, frame);
      offset += buf.length;
      chunkIndex += 1;
    };

    for await (const incoming of req) {
      const piece = Buffer.isBuffer(incoming) ? incoming : Buffer.from(incoming);
      bufferAcc = bufferAcc.length === 0 ? piece : Buffer.concat([bufferAcc, piece]);
      while (bufferAcc.length >= CHUNK_SIZE) {
        const slice = bufferAcc.subarray(0, CHUNK_SIZE);
        bufferAcc = bufferAcc.subarray(CHUNK_SIZE);
        await flushChunk(slice);
      }
    }

    if (bufferAcc.length > 0) {
      await flushChunk(bufferAcc);
    }

    const completeAck = await sendDeviceRpc(
      deviceId,
      { type: MSG.UPLOAD_COMPLETE, transferId },
      60000
    );

    if (completeAck.status !== 'ok') {
      throw new Error(completeAck.error || 'Device failed to finalize file');
    }

    const cacheCol = await col('file_metadata_cache');
    const now = new Date();
    await cacheCol.updateOne(
      { id: `${deviceId}:${volumeKey}:${fileId}` },
      {
        $set: {
          id: `${deviceId}:${volumeKey}:${fileId}`,
          device_id: deviceId,
          volume_key: volumeKey,
          entry_id: fileId,
          parent_id: parentId,
          relative_path: completeAck.relativePath,
          is_dir: false,
          size: Number(completeAck.size || totalSize),
          modified_at: now,
          encryption_version: 'e2ee-v1',
          key_version: keyVersion,
          wrapped_fek: wrappedFek,
          stream_header: streamHeader,
          encrypted_meta: encryptedMeta,
          cached_at: now,
        },
      },
      { upsert: true }
    );

    await transfersCol.updateOne(
      { id: transferId },
      {
        $set: {
          status: 'completed',
          bytes_transferred: completeAck.size,
          sha256: completeAck.sha256,
          storage_path: completeAck.relativePath,
          updated_at: now,
        },
      }
    );

    await logAudit({
      userId: req.session.userId,
      deviceId,
      eventType: 'E2EE_FILE_UPLOADED',
      ipAddress: req.ip,
      details: { volumeKey, fileId, keyVersion, size: completeAck.size },
    });

    return res.status(201).json({
      ok: true,
      transferId,
      fileId,
      relativePath: completeAck.relativePath,
      size: completeAck.size,
      sha256: completeAck.sha256,
      encryptionVersion,
    });
  } catch (err) {
    await transfersCol.updateOne(
      { id: transferId },
      { $set: { status: 'failed', error_message: err.message, updated_at: new Date() } }
    );
    return res.status(err.status || 500).json({ error: err.message, transferId });
  }
});

async function pipeCloudResponseToHttp({ res, upstreamResp, metaDoc, fileId, fallbackFilenameKey = '' }) {
  if (!upstreamResp.ok || !upstreamResp.body) return false;
  res.setHeader('Content-Type', 'application/octet-stream');
  res.setHeader('Cache-Control', 'no-store');
  const cLen = upstreamResp.headers.get('content-length');
  if (cLen) res.setHeader('Content-Length', cLen);
  res.setHeader('X-Cloudora-E2EE', metaDoc.encryption_version || 'e2ee-v2');
  res.setHeader('X-Cloudora-File-Id', metaDoc.entry_id || metaDoc.file_id || fileId);
  res.setHeader('X-Cloudora-Wrapped-Fek', metaDoc.wrapped_fek || '');
  res.setHeader('X-Cloudora-Stream-Header', metaDoc.stream_header || '');
  res.setHeader('X-Cloudora-Key-Version', String(metaDoc.key_version || 1));
  if (metaDoc.vault_key_version) res.setHeader('X-Cloudora-Vault-Key-Version', String(metaDoc.vault_key_version));
  if (metaDoc.vault_id) res.setHeader('X-Cloudora-Vault-Id', metaDoc.vault_id);
  if (metaDoc.key_wrap_nonce) res.setHeader('X-Cloudora-Key-Wrap-Nonce', metaDoc.key_wrap_nonce);
  if (metaDoc.frame_size) res.setHeader('X-Cloudora-Frame-Size', String(metaDoc.frame_size));
  if (metaDoc.integrity_hash) res.setHeader('X-Cloudora-Integrity-Hash', metaDoc.integrity_hash);
  const reader = upstreamResp.body.getReader();
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    if (value) res.write(Buffer.from(value));
  }
  res.end();
  return true;
}

export async function streamFromAnyCloudCache({ res, userId, deviceId, volumeKey, fileId }) {
  if (!fileId) return false;
  const cacheCol = await col('file_metadata_cache');
  const doc =
    (await cacheCol.findOne({ device_id: deviceId, volume_key: volumeKey, entry_id: fileId })) ||
    (await cacheCol.findOne({ user_id: userId, entry_id: fileId }));
  if (!doc) return false;

  // Tier 1: Google Drive Pool (Important or LRU-cached)
  if (doc.drive_account_id && doc.drive_file_id) {
    try {
      const drivesCol = await col('google_drive_accounts');
      const acc = await drivesCol.findOne({ id: doc.drive_account_id, user_id: userId });
      if (
        acc &&
        acc.enabled !== false &&
        acc.mode === getCloudCacheRole(doc) &&
        acc.status !== 'reauth_required'
      ) {
        const ticket = await mintDriveDownloadTicket(acc, doc.drive_file_id);
        const gdResp = await fetch(ticket.downloadUrl, {
          headers: { Authorization: `Bearer ${ticket.accessToken}` },
        });
        if (await pipeCloudResponseToHttp({ res, upstreamResp: gdResp, metaDoc: doc, fileId })) {
          await cacheCol.updateOne({ id: doc.id }, { $set: { drive_last_accessed_at: new Date() } }).catch(() => {});
          return true;
        }
        if (gdResp.status === 404 || gdResp.status === 410) {
          const hasOtherCloud = Boolean(doc.cloud_cache_key || doc.filebase_object_key || doc.video_cache_key || doc.video_cache_file_id);
          await cacheCol.updateOne(
            { id: doc.id },
            {
              $unset: { drive_account_id: '', drive_file_id: '', drive_size: '', drive_last_accessed_at: '' },
              $set: {
                storage_backend: hasOtherCloud ? 'hybrid' : 'agent',
                ...(doc.pinned_important ? { pin_pending_stage: true } : {}),
              },
            }
          ).catch(() => {});
        }
      }
    } catch {
      // Fall through to S3 cache / device
    }
  }

  // Tier 2: Any user-permitted S3 Cloud Cache (Tigris / DBByte / Filebase / B2)
  const provName = doc.cloud_cache_provider || (doc.filebase_object_key ? 'filebase' : '');
  const objectKey = doc.cloud_cache_key || doc.filebase_object_key || '';
  if (!provName || !objectKey) return false;

  const prov = await getEnabledProviderForUser(userId, provName, [getCloudCacheRole(doc)]);
  if (!prov) return false;
  try {
    const s3Url = await prov.presignDownload({ objectKey, expiresSec: 600 });
    const s3Resp = await fetch(s3Url);
    if (await pipeCloudResponseToHttp({ res, upstreamResp: s3Resp, metaDoc: doc, fileId })) {
      await cacheCol
        .updateOne(
          { id: doc.id },
          {
            $set: {
              cloud_cache_last_accessed_at: new Date(),
              ...(provName === 'filebase' ? { filebase_last_accessed_at: new Date() } : {}),
            },
          }
        )
        .catch(() => {});
      return true;
    }
    if (s3Resp.status === 404 || s3Resp.status === 410) {
      const hasDrive = Boolean(doc.drive_file_id);
      await cacheCol.updateOne(
        { id: doc.id },
        {
          $unset: {
            cloud_cache_provider: '',
            cloud_cache_key: '',
            cloud_cache_size: '',
            cloud_cache_last_accessed_at: '',
            ...(provName === 'filebase' ? { filebase_object_key: '', filebase_size: '', filebase_last_accessed_at: '' } : {}),
          },
          $set: {
            storage_backend: hasDrive ? 'hybrid' : 'agent',
            ...(doc.pinned_important ? { pin_pending_stage: true } : {}),
          },
        }
      ).catch(() => {});
    }
    return false;
  } catch {
    return false;
  }
}

export { streamFromAnyCloudCache as streamFromFilebaseCache };

export async function streamFileFromDevice({
  res,
  userId,
  deviceId,
  volumeKey,
  relPath,
  fileId = null,
  e2eeMeta = null,
  ip,
}) {
  if (!fileId) return renderRelayDeniedResponse(res);
  const cacheCol = await col('file_metadata_cache');
  const cached =
    (await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}` })) ||
    (await cacheCol.findOne({ user_id: userId, device_id: deviceId, entry_id: fileId }));
  if (!cached || renderRelayDenied(Number(cached.size))) return renderRelayDeniedResponse(res);
  const presence = getDevicePresence(deviceId);
  if (!presence.connected) {
    if (fileId && (await streamFromAnyCloudCache({ res, userId, deviceId, volumeKey, fileId }))) {
      return;
    }
    return res.status(503).json({ error: presence.reason || 'Device is offline', code: presence.code });
  }
  if (getActiveDownloadCount(deviceId) >= MAX_CONCURRENT_DOWNLOADS_PER_DEVICE) {
    return res.status(429).json({
      error: 'Too many concurrent downloads on this device',
      code: 'RATE_LIMIT_EXCEEDED',
    });
  }
  if (getActiveDownloadCount() >= MAX_CONCURRENT_DOWNLOADS_TOTAL) {
    return res.status(429).json({
      error: 'Server relay busy, please retry shortly',
      code: 'RATE_LIMIT_EXCEEDED',
    });
  }

  const transferId = crypto.randomUUID();
  const transfersCol = await col('transfers');
  const startedAt = Date.now();

  await transfersCol.insertOne({
    id: transferId,
    user_id: userId,
    device_id: deviceId,
    volume_key: volumeKey,
    direction: 'download',
    file_id: fileId || 'opaque',
    encryption_version: e2eeMeta ? 'e2ee-v1' : 'legacy',
    total_size: 0,
    bytes_transferred: 0,
    sha256: null,
    status: 'transferring',
    error_message: null,
    created_at: new Date(),
    updated_at: new Date(),
  });

  let headersSent = false;
  let bytesSent = 0;
  let chunkCount = 0;
  let expectedChunkIndex = 0;
  let expectedOffset = 0;
  let expectedTotalSize = null;
  let finished = false;
  let idleTimer = null;
  let drainTimer = null;

  return new Promise((resolve) => {
    const clearTimers = () => {
      if (idleTimer) { clearTimeout(idleTimer); idleTimer = null; }
      if (drainTimer) { clearTimeout(drainTimer); drainTimer = null; }
    };

    const cleanup = () => {
      clearTimers();
      unregisterDownloadStream(transferId);
    };

    const failTransfer = async (errMsg, errCode = 'TRANSFER_FAILED', httpStatus = 502) => {
      if (finished) return;
      finished = true;
      cleanup();
      if (isDeviceConnected(deviceId)) {
        sendDeviceRpc(deviceId, { type: MSG.TRANSFER_CANCEL, transferId }, 5000).catch(() => {});
      }
      await transfersCol.updateOne(
        { id: transferId },
        { $set: { status: 'failed', error_message: errMsg, error_code: errCode, updated_at: new Date() } }
      ).catch(() => {});
      console.warn(
        `[Transfer] failed id=${transferId} device=${deviceId} code=${errCode} chunks=${chunkCount} bytes=${bytesSent} ms=${Date.now() - startedAt}`
      );
      recordFlowLog({
        userId,
        direction: 'agent_to_client_ws',
        stage: 'ws_relay_download',
        provider: 'render_ws',
        accountLabel: 'Render WebSocket Relay',
        role: 'ws_fallback',
        deviceId,
        fileId: fileId || '',
        fileName: relPath.split('/').pop() || '',
        sizeBytes: bytesSent,
        durationMs: Date.now() - startedAt,
        status: 'failed',
        detail: `[${errCode}] ${errMsg}`,
      }).catch(() => {});
      if (!headersSent && !res.headersSent) {
        if (fileId && (await streamFromAnyCloudCache({ res, userId, deviceId, volumeKey, fileId }))) {
          resolve();
          return;
        }
        res.status(httpStatus).json({ error: errMsg, code: errCode, transferId });
      } else {
        res.destroy(new Error(errMsg));
      }
      resolve();
    };

    const resetIdleTimer = () => {
      if (idleTimer) clearTimeout(idleTimer);
      idleTimer = setTimeout(() => {
        failTransfer('Transfer timed out waiting for device chunk', 'TRANSFER_TIMEOUT', 504);
      }, TRANSFER_IDLE_TIMEOUT_MS);
      if (typeof idleTimer.unref === 'function') idleTimer.unref();
    };

    resetIdleTimer();

    registerDownloadStream(transferId, deviceId, {
      onChunk: (header, payload) => {
        if (finished) return;
        resetIdleTimer();

        if (typeof header.chunkIndex === 'number' && header.chunkIndex !== expectedChunkIndex) {
          failTransfer(
            `Out-of-order chunk (expected ${expectedChunkIndex}, got ${header.chunkIndex})`,
            'INVALID_CHUNK_ORDER',
            502
          );
          return;
        }
        if (typeof header.offset === 'number' && header.offset !== expectedOffset) {
          failTransfer(
            `Unexpected chunk offset (expected ${expectedOffset}, got ${header.offset})`,
            'INVALID_CHUNK_OFFSET',
            502
          );
          return;
        }
        if (expectedTotalSize === null && typeof header.totalSize === 'number' && header.totalSize >= 0) {
          expectedTotalSize = header.totalSize;
        }

        if (!headersSent) {
          headersSent = true;
          res.setHeader('Content-Type', 'application/octet-stream');
          res.setHeader('Cache-Control', 'no-store');
          res.setHeader('X-Accel-Buffering', 'no');
          res.setHeader('X-Cloudora-Transfer-Id', transferId);
          if (header.totalSize) {
            res.setHeader('Content-Length', String(header.totalSize));
          }
          res.setHeader('X-Content-Type-Options', 'nosniff');
          if (e2eeMeta) {
            const effectiveE2ee = header.encryptionVersion || e2eeMeta.encryptionVersion || 'e2ee-v1';
            const headerFrameSize = Number(header.frameSize || 0);
            const metaFrameSize = Number(e2eeMeta.frameSize || 0);
            const effectiveFrameSize =
              headerFrameSize > 0
                ? headerFrameSize
                : effectiveE2ee === 'e2ee-v2' && e2eeMeta.encryptionVersion && e2eeMeta.encryptionVersion !== 'e2ee-v2'
                ? 1048576
                : metaFrameSize;
            res.setHeader('X-Cloudora-E2EE', effectiveE2ee);
            res.setHeader('X-Cloudora-File-Id', e2eeMeta.fileId || '');
            res.setHeader('X-Cloudora-Wrapped-Fek', e2eeMeta.wrappedFek || '');
            res.setHeader('X-Cloudora-Stream-Header', effectiveE2ee === 'e2ee-v2' ? '' : e2eeMeta.streamHeader || '');
            res.setHeader('X-Cloudora-Key-Version', String(e2eeMeta.keyVersion || 1));
            if (e2eeMeta.vaultKeyVersion) res.setHeader('X-Cloudora-Vault-Key-Version', String(e2eeMeta.vaultKeyVersion));
            if (e2eeMeta.vaultId) res.setHeader('X-Cloudora-Vault-Id', e2eeMeta.vaultId);
            if (e2eeMeta.keyWrapNonce) res.setHeader('X-Cloudora-Key-Wrap-Nonce', e2eeMeta.keyWrapNonce);
            if (effectiveFrameSize > 0) res.setHeader('X-Cloudora-Frame-Size', String(effectiveFrameSize));
            if (e2eeMeta.integrityHash) res.setHeader('X-Cloudora-Integrity-Hash', e2eeMeta.integrityHash);
          }
          res.flushHeaders?.();
        }

        expectedChunkIndex += 1;
        expectedOffset += payload.length;
        chunkCount += 1;
        bytesSent += payload.length;

        const writableOk = res.write(payload);
        if (!writableOk) {
          if (res.writableLength > MAX_HTTP_WRITE_BUFFER_BYTES && !drainTimer) {
            drainTimer = setTimeout(() => {
              failTransfer('Client download too slow; buffer limit reached', 'CLIENT_DISCONNECTED', 504);
            }, 30000);
            if (typeof drainTimer.unref === 'function') drainTimer.unref();
            res.once('drain', () => {
              if (drainTimer) { clearTimeout(drainTimer); drainTimer = null; }
            });
          }
        }
      },
      onComplete: async (msg) => {
        if (finished) return;
        const reportedTotal = typeof msg.totalSize === 'number' ? msg.totalSize : expectedTotalSize;
        if (reportedTotal != null && bytesSent !== reportedTotal) {
          await failTransfer(
            `Truncated device stream (${bytesSent} of ${reportedTotal} bytes)`,
            'ENCRYPTED_STREAM_TRUNCATED',
            502
          );
          return;
        }
        finished = true;
        cleanup();
        if (!headersSent) {
          res.setHeader('Content-Type', 'application/octet-stream');
          res.setHeader('Content-Length', '0');
        }
        res.end();
        const finalBytes = reportedTotal || bytesSent;
        await transfersCol.updateOne(
          { id: transferId },
          {
            $set: {
              status: 'completed',
              total_size: finalBytes,
              bytes_transferred: finalBytes,
              sha256: msg.sha256 || null,
              updated_at: new Date(),
            },
          }
        );
        recordFlowLog({
          userId,
          direction: 'agent_to_client_ws',
          stage: 'ws_relay_download',
          provider: 'render_ws',
          accountLabel: 'Render WebSocket Relay',
          role: 'ws_fallback',
          deviceId,
          fileId: fileId || '',
          fileName: relPath.split('/').pop() || '',
          sizeBytes: finalBytes,
          durationMs: Date.now() - startedAt,
          status: 'ok',
          detail: `${chunkCount} chunks relayed via WS`,
        }).catch(() => {});
        console.info(
          `[Transfer] completed id=${transferId} device=${deviceId} chunks=${chunkCount} bytes=${finalBytes} ms=${Date.now() - startedAt}`
        );
        await logAudit({
          userId,
          deviceId,
          eventType: 'E2EE_FILE_DOWNLOADED',
          ipAddress: ip,
          details: { volumeKey, fileId: fileId || 'opaque', size: finalBytes },
        });
        resolve();
      },
      onError: async (err) => {
        const msg = err?.message || 'Transfer failed';
        const isNotFound = /not found|enoent|no such file/i.test(msg);
        const code = err?.code || (isNotFound ? 'SOURCE_FILE_NOT_FOUND' : 'TRANSFER_FAILED');
        const status = isNotFound ? 404 : 502;
        await failTransfer(msg, code, status);
      },
    });

    res.on('close', () => {
      if (finished) return;
      finished = true;
      cleanup();
      if (isDeviceConnected(deviceId)) {
        sendDeviceRpc(deviceId, { type: MSG.TRANSFER_CANCEL, transferId }, 5000).catch(() => {});
      }
      transfersCol.updateOne(
        { id: transferId },
        { $set: { status: 'cancelled', error_code: 'CLIENT_DISCONNECTED', updated_at: new Date() } }
      ).catch(() => {});
      console.info(
        `[Transfer] cancelled_by_client id=${transferId} device=${deviceId} chunks=${chunkCount} bytes=${bytesSent} ms=${Date.now() - startedAt}`
      );
      resolve();
    });

    res.on('error', (err) => {
      failTransfer(err?.message || 'HTTP response error', 'CLIENT_DISCONNECTED', 500);
    });

    const dispatched = sendDeviceNotification(deviceId, {
      type: MSG.DOWNLOAD_REQUEST,
      transferId,
      volumeKey,
      path: relPath,
      fileId: fileId || '',
      encryptionVersion: e2eeMeta?.encryptionVersion || '',
      wrappedFek: e2eeMeta?.wrappedFek || '',
      keyVersion: e2eeMeta?.keyVersion || 1,
      vaultId: e2eeMeta?.vaultId || '',
      vaultKeyVersion: e2eeMeta?.vaultKeyVersion || e2eeMeta?.keyVersion || 1,
      keyWrapNonce: e2eeMeta?.keyWrapNonce || '',
      userId: String(userId || ''),
      offset: 0,
      chunkSize: CHUNK_SIZE,
    });
    if (!dispatched) {
      failTransfer('Device is offline', 'DEVICE_NOT_CONNECTED', 503);
    }
  });
}

router.get('/download', requireAuth, async (req, res) => {
  const deviceId = String(req.query.deviceId || '');
  const volumeKey = String(req.query.volumeKey || 'internal');
  const fileId = String(req.query.fileId || '');
  const rawPath = String(req.query.path || '').replace(/^\/+/, '');

  if (!deviceId || !['internal', 'microsd'].includes(volumeKey) || (!fileId && !rawPath)) {
    return res.status(400).json({ error: 'deviceId, volumeKey, and fileId (or path) are required' });
  }
  if (rawPath.includes('..') || rawPath.includes('\0')) {
    return res.status(400).json({ error: 'Invalid path' });
  }

  const devicesCol = await col('devices');
  const own = await devicesCol.findOne({ id: deviceId, user_id: req.session.userId });
  if (!own) return res.status(404).json({ error: 'Device not found' });
  if (own.status === 'revoked') return res.status(403).json({ error: 'Device revoked' });

  let storagePath = rawPath;
  let e2eeMeta = null;
  let relaySize = null;

  let effectiveVolumeKey = volumeKey;
  if (fileId) {
    const cacheCol = await col('file_metadata_cache');
    const cached =
      (await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}` })) ||
      (await cacheCol.findOne({ user_id: req.session.userId, device_id: deviceId, entry_id: fileId }));
    if (cached) {
      relaySize = Number(cached.size);
      effectiveVolumeKey = cached.volume_key || volumeKey;
      storagePath = cached.relative_path || `.cloudora-vault/${fileId}.clde`;
      if (['e2ee-v1', 'e2ee-v2', 'e2ee-v3'].includes(cached.encryption_version)) {
        e2eeMeta = {
          encryptionVersion: cached.encryption_version,
          fileId: cached.entry_id,
          wrappedFek: cached.wrapped_fek,
          vaultKeyNonce: undefined,
          keyWrapNonce: cached.key_wrap_nonce || '',
          vaultId: cached.vault_id || '',
          vaultKeyVersion: cached.vault_key_version || cached.key_version || 1,
          frameSize: cached.frame_size || 0,
          integrityHash: cached.integrity_hash || '',
          streamHeader: cached.stream_header || '',
          keyVersion: cached.key_version || 1,
        };
      }
    } else if (!storagePath) {
      storagePath = `.cloudora-vault/${fileId}.clde`;
    }
  }

  if (renderRelayDenied(relaySize)) return renderRelayDeniedResponse(res);

  if (fileId) {
    const jobsCol = await col('delivery_jobs');
    const stagedJob = await jobsCol.findOne({
      user_id: req.session.userId,
      dest_device_id: deviceId,
      file_id: fileId,
      status: { $in: ['STAGED', 'WAITING_FOR_AGENT', 'AGENT_CONNECTED', 'DELIVERING', 'FAILED_RETRYABLE'] },
    });
    if (stagedJob?.provider === 'gdrive' && stagedJob.drive_account_id && stagedJob.drive_file_id) {
      try {
        const drivesCol = await col('google_drive_accounts');
        const acc = await drivesCol.findOne({ id: stagedJob.drive_account_id, user_id: req.session.userId });
        if (
          acc &&
          acc.enabled !== false &&
          acc.mode === getDeliveryJobRole(stagedJob) &&
          acc.status !== 'reauth_required'
        ) {
          const ticket = await mintDriveDownloadTicket(acc, stagedJob.drive_file_id);
          const gdResp = await fetch(ticket.downloadUrl, {
            headers: { Authorization: `Bearer ${ticket.accessToken}` },
          });
          if (await pipeCloudResponseToHttp({ res, upstreamResp: gdResp, metaDoc: stagedJob, fileId })) {
            return;
          }
        }
      } catch {
        // Fall through to Cloud cache / device stream
      }
    } else if (stagedJob?.object_key) {
      const provider = await getEnabledProviderForUser(req.session.userId, stagedJob.provider, [
        getDeliveryJobRole(stagedJob),
      ]);
      if (provider && provider.isConfigured()) {
        try {
          const dlUrl = await provider.presignDownload({ objectKey: stagedJob.object_key, expiresSec: 600 });
          const stResp = await fetch(dlUrl);
          if (await pipeCloudResponseToHttp({ res, upstreamResp: stResp, metaDoc: stagedJob, fileId })) {
            return;
          }
        } catch {
          // Fall through to Cloud cache / device stream
        }
      }
    }

    // Fetch strictly from Cloud first (Google Drive or any S3 LRU) whenever present — never touch Agent device!
    if (await streamFromAnyCloudCache({ res, userId: req.session.userId, deviceId, volumeKey: effectiveVolumeKey, fileId })) {
      return;
    }
  }

  return streamFileFromDevice({
    res,
    userId: req.session.userId,
    deviceId,
    volumeKey: effectiveVolumeKey,
    relPath: storagePath,
    fileId: fileId || null,
    e2eeMeta,
    ip: req.ip,
  });
});

// Fetch E2EE file metadata + Agent's ephemeral X25519 public key for range-based transit encryption
router.get('/e2ee-meta', requireAuth, async (req, res) => {
  const deviceId = String(req.query.deviceId || '');
  const volumeKey = String(req.query.volumeKey || 'internal');
  const fileId = String(req.query.fileId || '');
  const rawPath = String(req.query.path || '').replace(/^\/+/, '');

  if (!deviceId || !['internal', 'microsd'].includes(volumeKey) || (!fileId && !rawPath)) {
    return res.status(400).json({ error: 'deviceId, volumeKey, and fileId (or path) are required' });
  }

  const devicesCol = await col('devices');
  const own = await devicesCol.findOne({ id: deviceId, user_id: req.session.userId });
  if (!own) return res.status(404).json({ error: 'Device not found' });
  if (own.status === 'revoked') return res.status(403).json({ error: 'Device revoked' });

  const presence = getDevicePresence(deviceId);
  if (!presence.connected) {
    return res.status(503).json({ error: presence.reason || 'Device is offline', code: presence.code });
  }

  let storagePath = rawPath;
  let encryptionVersion = 'legacy';
  let wrappedFek = '';
  let streamHeader = '';
  let keyVersion = 1;
  let vaultKeyVersion = 1;
  let vaultId = '';
  let keyWrapNonce = '';

  let effectiveVolumeKey = volumeKey;
  if (fileId) {
    const cacheCol = await col('file_metadata_cache');
    const cached =
      (await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}` })) ||
      (await cacheCol.findOne({ user_id: req.session.userId, device_id: deviceId, entry_id: fileId }));
    if (cached) {
      effectiveVolumeKey = cached.volume_key || volumeKey;
      storagePath = cached.relative_path || `.cloudora-vault/${fileId}.clde`;
      if (['e2ee-v1', 'e2ee-v2', 'e2ee-v3'].includes(cached.encryption_version)) {
        encryptionVersion = cached.encryption_version;
        wrappedFek = cached.wrapped_fek || '';
        streamHeader = cached.stream_header || '';
        keyVersion = cached.key_version || 1;
        vaultKeyVersion = Number(cached.vault_key_version || cached.key_version || 1);
        vaultId = cached.vault_id || '';
        keyWrapNonce = cached.key_wrap_nonce || '';
      }
    } else if (!storagePath) {
      storagePath = `.cloudora-vault/${fileId}.clde`;
    }
  }

  return res.json({
    fileId: fileId || null,
    storagePath,
    encryptionVersion,
    wrappedFek,
    streamHeader,
    keyVersion,
    vaultKeyVersion,
    vaultId,
    keyWrapNonce,
    agentBoxPub: getDeviceAgentPubKey(deviceId),
  });
});

// Range-based encrypted transfer: Agent decrypts .clde locally (if e2ee-v1), seeks to offset,
// and encrypts the requested byte range in transit using clientEphPub <-> agentBoxPub ECDH.
router.get('/range', requireAuth, async (req, res) => {
  const deviceId = String(req.query.deviceId || '');
  const volumeKey = String(req.query.volumeKey || 'internal');
  const fileId = String(req.query.fileId || '');
  const rawPath = String(req.query.path || '').replace(/^\/+/, '');
  const offset = Math.max(0, Number.parseInt(String(req.query.offset || '0'), 10) || 0);
  const length = Math.min(2 * 1024 * 1024, Math.max(1, Number.parseInt(String(req.query.length || String(1024 * 1024)), 10) || 1024 * 1024));
  if (renderRelayDenied(length)) return renderRelayDeniedResponse(res);
  const clientEphPub = String(req.query.clientEphPub || '');
  const sealedKey = String(req.query.sealedKey || '');

  if (!deviceId || !['internal', 'microsd'].includes(volumeKey) || (!fileId && !rawPath)) {
    return res.status(400).json({ error: 'deviceId, volumeKey, and fileId (or path) are required' });
  }
  if (rawPath.includes('..') || rawPath.includes('\0')) {
    return res.status(400).json({ error: 'Invalid path' });
  }

  const devicesCol = await col('devices');
  const own = await devicesCol.findOne({ id: deviceId, user_id: req.session.userId });
  if (!own) return res.status(404).json({ error: 'Device not found' });
  if (own.status === 'revoked') return res.status(403).json({ error: 'Device revoked' });

  const presence = getDevicePresence(deviceId);
  if (!presence.connected) {
    return res.status(503).json({ error: presence.reason || 'Device is offline', code: presence.code });
  }
  if (getActiveDownloadCount(deviceId) >= MAX_CONCURRENT_DOWNLOADS_PER_DEVICE) {
    return res.status(429).json({ error: 'Too many concurrent downloads on this device', code: 'RATE_LIMIT_EXCEEDED' });
  }
  if (getActiveDownloadCount() >= MAX_CONCURRENT_DOWNLOADS_TOTAL) {
    return res.status(429).json({ error: 'Server relay busy, please retry shortly', code: 'RATE_LIMIT_EXCEEDED' });
  }

  let storagePath = rawPath;
  if (fileId) {
    const cacheCol = await col('file_metadata_cache');
    const cached = await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}` });
    storagePath = cached?.relative_path || rawPath || `.cloudora-vault/${fileId}.clde`;
  }

  const transferId = crypto.randomUUID();
  const startedAt = Date.now();
  let headersSent = false;
  let bytesSent = 0;
  let chunkCount = 0;
  let expectedChunkIndex = 0;
  let finished = false;
  let idleTimer = null;

  return new Promise((resolve) => {
    const cleanup = () => {
      if (idleTimer) { clearTimeout(idleTimer); idleTimer = null; }
      unregisterDownloadStream(transferId);
    };

    const failRange = (errMsg, errCode = 'TRANSFER_FAILED', httpStatus = 502) => {
      if (finished) return;
      finished = true;
      cleanup();
      if (isDeviceConnected(deviceId)) {
        sendDeviceRpc(deviceId, { type: MSG.TRANSFER_CANCEL, transferId }, 5000).catch(() => {});
      }
      console.warn(`[RangeTransfer] failed id=${transferId} device=${deviceId} code=${errCode} ms=${Date.now() - startedAt}`);
      if (!headersSent && !res.headersSent) {
        res.status(httpStatus).json({ error: errMsg, code: errCode, transferId });
      } else {
        res.destroy(new Error(errMsg));
      }
      resolve();
    };

    const resetIdle = () => {
      if (idleTimer) clearTimeout(idleTimer);
      idleTimer = setTimeout(() => {
        failRange('Range transfer timed out waiting for device', 'TRANSFER_TIMEOUT', 504);
      }, TRANSFER_IDLE_TIMEOUT_MS);
      if (typeof idleTimer.unref === 'function') idleTimer.unref();
    };
    resetIdle();

    registerDownloadStream(transferId, deviceId, {
      onChunk: (header, payload) => {
        if (finished) return;
        resetIdle();
        if (typeof header.chunkIndex === 'number' && header.chunkIndex !== expectedChunkIndex) {
          failRange(`Out-of-order range chunk (${header.chunkIndex})`, 'INVALID_CHUNK_ORDER', 502);
          return;
        }
        expectedChunkIndex += 1;

        if (!headersSent) {
          headersSent = true;
          res.setHeader('Content-Type', 'application/octet-stream');
          res.setHeader('Cache-Control', 'no-store');
          res.setHeader('X-Accel-Buffering', 'no');
          res.setHeader('X-Cloudora-Transfer-Id', transferId);
          res.setHeader('X-Cloudora-Transit-E2EE', clientEphPub ? 'transit-e2ee-v1' : 'legacy');
          res.setHeader('X-Cloudora-Range-Offset', String(offset));
          if (header.totalSize != null) {
            res.setHeader('X-Cloudora-Plain-Total', String(header.totalSize));
          }
          res.flushHeaders?.();
        }
        chunkCount += 1;
        bytesSent += payload.length;
        res.write(payload);
      },
      onComplete: () => {
        if (finished) return;
        finished = true;
        cleanup();
        if (!headersSent) {
          res.setHeader('Content-Type', 'application/octet-stream');
          res.setHeader('X-Cloudora-Transfer-Id', transferId);
        }
        res.end();
        console.info(`[RangeTransfer] completed id=${transferId} offset=${offset} chunks=${chunkCount} bytes=${bytesSent} ms=${Date.now() - startedAt}`);
        resolve();
      },
      onError: (err) => {
        const msg = err?.message || 'Range transfer failed';
        const isNotFound = /not found|enoent|no such file/i.test(msg);
        failRange(msg, isNotFound ? 'SOURCE_FILE_NOT_FOUND' : 'TRANSFER_FAILED', isNotFound ? 404 : 502);
      },
    });

    res.on('close', () => {
      if (finished) return;
      finished = true;
      cleanup();
      if (isDeviceConnected(deviceId)) {
        sendDeviceRpc(deviceId, { type: MSG.TRANSFER_CANCEL, transferId }, 5000).catch(() => {});
      }
      resolve();
    });

    sendDeviceRpc(
      deviceId,
      {
        type: MSG.DOWNLOAD_RANGE_REQUEST,
        transferId,
        volumeKey,
        path: storagePath,
        fileId: fileId || '',
        offset,
        length,
        clientEphPub,
        sealedKey,
        chunkSize: 512 * 1024,
      },
      10000
    ).catch((err) => {
      failRange(err?.message || 'Failed to dispatch range request', err?.code || 'DEVICE_NOT_CONNECTED', 503);
    });
  });
});

router.post('/:id/cancel', requireAuth, async (req, res) => {
  try {
    const transfersCol = await col('transfers');
    const tr = await transfersCol.findOne({ id: req.params.id, user_id: req.session.userId });
    if (!tr) return res.status(404).json({ error: 'Transfer not found' });
    if (isDeviceConnected(tr.device_id)) {
      await sendDeviceRpc(tr.device_id, { type: MSG.TRANSFER_CANCEL, transferId: req.params.id }).catch(() => {});
    }
    await transfersCol.updateOne({ id: req.params.id }, { $set: { status: 'cancelled', updated_at: new Date() } });
    return res.json({ ok: true });
  } catch {
    return res.status(500).json({ error: 'Failed to cancel transfer' });
  }
});

// Resumable E2EE chunked upload endpoints (Ciphertext only: Client -> Relay -> Storage Agent)
router.post('/upload/init', requireAuth, async (req, res) => {
  try {
    const {
      deviceId,
      volumeKey = 'internal',
      fileId,
      parentId = 'root',
      encryptionVersion,
      wrappedFek,
      keyWrapNonce = '',
      vaultId = '',
      frameSize = 0,
      integrityHash = '',
      streamHeader = '',
      encryptedMeta,
      keyVersion = 1,
      vaultKeyVersion = null,
      totalSize = 0,
      plainSize = 0,
      chunkSize = 0,
      sha256 = null,
      transferId: requestedTransferId = null,
      resume = false,
    } = req.body || {};

    if (renderRelayDenied(Number(totalSize || 0))) return renderRelayDeniedResponse(res);

    if (!deviceId || !['internal', 'microsd'].includes(volumeKey)) {
      return res.status(400).json({ error: 'Valid deviceId and volumeKey are required' });
    }
    const isV2 = encryptionVersion === 'e2ee-v2';
    const isV3 = encryptionVersion === 'e2ee-v3';
    const isSeekableV3 = isV3 && !streamHeader && (Boolean(vaultId) || Number(frameSize || 0) > 0 || Number(chunkSize || 0) > 0);
    if (!['e2ee-v1', 'e2ee-v2', 'e2ee-v3'].includes(encryptionVersion) || !fileId || !wrappedFek || (!isV2 && !isSeekableV3 && !streamHeader) || !encryptedMeta) {
      return res.status(400).json({ error: 'E2EE envelope required: plaintext uploads are forbidden' });
    }
    if (!/^[a-zA-Z0-9_-]{8,128}$/.test(String(fileId))) {
      return res.status(400).json({ error: 'Invalid opaque fileId' });
    }

    const devicesCol = await col('devices');
    const own = await devicesCol.findOne({ id: deviceId, user_id: req.session.userId });
    if (!own) return res.status(404).json({ error: 'Device not found' });
    if (own.status === 'revoked') return res.status(403).json({ error: 'Device revoked' });
    if (!isDeviceConnected(deviceId)) return res.status(503).json({ error: 'Device is offline' });

    const transfersCol = await col('transfers');
    let transferId = null;
    let canResume = false;
    if (resume && requestedTransferId) {
      const existing = await transfersCol.findOne({
        id: String(requestedTransferId),
        user_id: req.session.userId,
        device_id: deviceId,
        volume_key: volumeKey,
      });
      if (existing && existing.status !== 'completed' && existing.status !== 'cancelled') {
        transferId = existing.id;
        canResume = true;
        await transfersCol.updateOne(
          { id: transferId },
          { $set: { status: 'transferring', error_message: null, updated_at: new Date() } }
        );
      }
    }

    const opaqueStorageName = isV3 ? `${fileId}.clde3` : isV2 ? `${fileId}.clde2` : `${fileId}.clde`;

    if (!transferId) {
      transferId = crypto.randomUUID();
      await transfersCol.insertOne({
        id: transferId,
        user_id: req.session.userId,
        device_id: deviceId,
        volume_key: volumeKey,
        direction: 'upload',
        file_id: String(fileId),
        parent_id: String(parentId),
        encryption_version: isV3 ? 'e2ee-v3' : isV2 ? 'e2ee-v2' : 'e2ee-v1',
        key_version: Number(keyVersion),
        vault_key_version: Number(vaultKeyVersion || keyVersion),
        wrapped_fek: String(wrappedFek),
        ...(keyWrapNonce ? { key_wrap_nonce: String(keyWrapNonce) } : {}),
        ...(vaultId ? { vault_id: String(vaultId) } : {}),
        ...(frameSize ? { frame_size: Number(frameSize) } : {}),
        ...(integrityHash ? { integrity_hash: String(integrityHash) } : {}),
        stream_header: String(streamHeader || ''),
        encrypted_meta: String(encryptedMeta),
        total_size: Number(totalSize || 0),
        plain_size: Number(plainSize || totalSize || 0),
        chunk_size: Number(chunkSize || (isV2 ? 1048576 : CHUNK_SIZE)),
        bytes_transferred: 0,
        sha256: sha256 ? String(sha256).toLowerCase() : null,
        status: 'transferring',
        error_message: null,
        created_at: new Date(),
        updated_at: new Date(),
      });
    }

    const startAck = await sendDeviceRpc(deviceId, {
      type: MSG.UPLOAD_START,
      transferId,
      volumeKey,
      targetDir: '.cloudora-vault',
      fileName: opaqueStorageName,
      fileId: String(fileId),
      encryptionVersion: isV3 ? 'e2ee-v3' : isV2 ? 'e2ee-v2' : 'e2ee-v1',
      keyVersion: Number(keyVersion),
      vaultKeyVersion: Number(vaultKeyVersion || keyVersion),
      wrappedFek: String(wrappedFek),
      ...(keyWrapNonce ? { keyWrapNonce: String(keyWrapNonce) } : {}),
      ...(vaultId ? { vaultId: String(vaultId) } : {}),
      ...(frameSize ? { frameSize: Number(frameSize) } : {}),
      ...(integrityHash ? { integrityHash: String(integrityHash) } : {}),
      userId: String(req.session.userId),
      streamHeader: String(streamHeader || ''),
      encryptedMeta: String(encryptedMeta),
      totalSize: Number(totalSize || 0),
      expectedSha256: sha256 ? String(sha256).toLowerCase() : null,
      chunkSize: CHUNK_SIZE,
      resume: canResume,
    });

    if (startAck.status !== 'ok') {
      throw new Error(startAck.error || 'Device rejected upload start');
    }

    return res.status(201).json({
      transferId,
      fileId: String(fileId),
      offset: startAck.offset || 0,
      chunkSize: CHUNK_SIZE,
      resumed: Boolean((startAck.offset || 0) > 0),
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to init upload' });
  }
});

router.post('/upload/chunk', requireAuth, async (req, res) => {
  const transferId = String(req.query.transferId || '');
  const offset = Number(req.query.offset || 0);
  const chunkIndex = Number(req.query.chunkIndex || 0);
  if (!transferId) return res.status(400).json({ error: 'transferId is required' });

  const transfersCol = await col('transfers');
  const tr = await transfersCol.findOne({ id: transferId, user_id: req.session.userId });
  if (!tr) return res.status(404).json({ error: 'Transfer not found' });
  if (renderRelayDenied(Number(tr.total_size || 0))) return renderRelayDeniedResponse(res);
  if (!isDeviceConnected(tr.device_id)) return res.status(503).json({ error: 'Device is offline' });

  try {
    const chunks = [];
    for await (const c of req) {
      chunks.push(Buffer.isBuffer(c) ? c : Buffer.from(c));
    }
    const buf = Buffer.concat(chunks);
    const chunkSha256 = crypto.createHash('sha256').update(buf).digest('hex');

    const frame = encodeBinaryFrame(
      {
        protocolVersion: '1.0',
        type: MSG.UPLOAD_CHUNK,
        requestId: crypto.randomUUID(),
        transferId,
        deviceId: tr.device_id,
        chunkIndex,
        offset,
        length: buf.length,
        chunkSha256,
      },
      buf
    );
    await sendBinaryToDevice(tr.device_id, frame);

    const newBytes = offset + buf.length;
    await transfersCol.updateOne(
      { id: transferId },
      { $set: { bytes_transferred: newBytes, updated_at: new Date() } }
    );

    return res.json({ ok: true, bytesTransferred: newBytes });
  } catch (err) {
    await transfersCol.updateOne(
      { id: transferId },
      { $set: { status: 'failed', error_message: err.message, updated_at: new Date() } }
    );
    return res.status(err.status || 500).json({ error: err.message });
  }
});

router.post('/upload/finish', requireAuth, async (req, res) => {
  const { transferId } = req.body || {};
  if (!transferId) return res.status(400).json({ error: 'transferId is required' });

  const transfersCol = await col('transfers');
  const tr = await transfersCol.findOne({ id: transferId, user_id: req.session.userId });
  if (!tr) return res.status(404).json({ error: 'Transfer not found' });

  try {
    const completeAck = await sendDeviceRpc(
      tr.device_id,
      { type: MSG.UPLOAD_COMPLETE, transferId },
      60000
    );
    if (completeAck.status !== 'ok') {
      throw new Error(completeAck.error || 'Device failed to finalize file');
    }

    const now = new Date();
    const cacheCol = await col('file_metadata_cache');
    if (completeAck.relativePath) {
      await cacheCol.deleteMany({
        device_id: tr.device_id,
        volume_key: tr.volume_key,
        relative_path: completeAck.relativePath,
        is_dir: false,
        entry_id: { $ne: tr.file_id },
      });
    }
    await cacheCol.updateOne(
      { id: `${tr.device_id}:${tr.volume_key}:${tr.file_id}` },
      {
        $set: {
          id: `${tr.device_id}:${tr.volume_key}:${tr.file_id}`,
          user_id: req.session.userId,
          device_id: tr.device_id,
          volume_key: tr.volume_key,
          entry_id: tr.file_id,
          parent_id: tr.parent_id || 'root',
          relative_path: completeAck.relativePath,
          storage_backend: 'agent',
          is_dir: false,
          size: Number(completeAck.size || tr.total_size),
          plain_size: Number(tr.plain_size || completeAck.size || tr.total_size),
          chunk_size: Number(tr.chunk_size || 0),
          modified_at: now,
          encryption_version:
            tr.encryption_version === 'e2ee-v3'
              ? 'e2ee-v3'
              : String(completeAck.relativePath || '').startsWith('.cloudora-vault/')
              ? tr.encryption_version || 'e2ee-v1'
              : 'e2ee-v2',
          key_version: tr.key_version || 1,
          vault_key_version: Number(tr.vault_key_version || tr.key_version || 1),
          wrapped_fek: tr.wrapped_fek,
          ...(tr.key_wrap_nonce ? { key_wrap_nonce: tr.key_wrap_nonce } : {}),
          ...(tr.vault_id ? { vault_id: tr.vault_id } : {}),
          ...(tr.frame_size ? { frame_size: tr.frame_size } : {}),
          ...(tr.integrity_hash ? { integrity_hash: tr.integrity_hash } : {}),
          stream_header:
            tr.encryption_version === 'e2ee-v3' || String(completeAck.relativePath || '').startsWith('.cloudora-vault/')
              ? tr.stream_header || ''
              : '',
          encrypted_meta: tr.encrypted_meta,
          cached_at: now,
          uploaded_at: now,
          ...(() => {
            const taken = sanitizeCaptureDate(now);
            const buckets = extractDateBuckets(taken);
            return {
              taken_at: taken,
              capture_year: buckets.year,
              capture_month: buckets.month,
              capture_day: buckets.day,
              media_kind: inferMediaKind({ vault_id: tr.vault_id, relative_path: completeAck.relativePath }),
            };
          })(),
        },
      },
      { upsert: true }
    );
    await invalidateUserPhotoCaches(req.session.userId);

    await transfersCol.updateOne(
      { id: transferId },
      {
        $set: {
          status: 'completed',
          bytes_transferred: completeAck.size,
          sha256: completeAck.sha256,
          storage_path: completeAck.relativePath,
          updated_at: now,
        },
      }
    );

    await logAudit({
      userId: req.session.userId,
      deviceId: tr.device_id,
      eventType: 'E2EE_FILE_UPLOADED',
      ipAddress: req.ip,
      details: { volumeKey: tr.volume_key, fileId: tr.file_id, keyVersion: tr.key_version, size: completeAck.size },
    });

    recordActivityEvent({
      userId: req.session.userId,
      category: 'upload',
      action: 'upload_completed',
      deviceId: tr.device_id,
      mediaKind: inferMediaKind({ vault_id: tr.vault_id, relative_path: completeAck.relativePath }),
      sizeBytes: Number(completeAck.size || tr.total_size || 0),
      itemCount: 1,
      status: 'ok',
      backupStatus: 'backed_up',
    }).catch(() => {});

    return res.status(201).json({
      ok: true,
      transferId,
      fileId: tr.file_id,
      relativePath: completeAck.relativePath,
      size: completeAck.size,
      sha256: completeAck.sha256,
      encryptionVersion: tr.encryption_version || 'e2ee-v1',
    });
  } catch (err) {
    await transfersCol.updateOne(
      { id: transferId },
      { $set: { status: 'failed', error_message: err.message, updated_at: new Date() } }
    );
    return res.status(err.status || 500).json({ error: err.message });
  }
});

const B2_STAGE_TTL_MS = 60 * 60 * 1000; // 1 hour max for transient Agent-staged objects

// Never delete persistent Video Head/Tail caches by age — only evict via Important-protected LRU when quota fills.
// Only clean up transient .st.clde2 objects staged by the Agent for viewing/downloading.
async function pruneExpiredVideoStageObjects() {
  try {
    const cacheCol = await col('file_metadata_cache');
    const stageCutoff = new Date(Date.now() - B2_STAGE_TTL_MS);

    const expiredStages = await cacheCol
      .find({
        $or: [
          { video_cache_stage_key: { $exists: true, $ne: '' }, video_cache_stage_at: { $lt: stageCutoff } },
          { b2_stage_key: { $exists: true, $ne: '' }, b2_stage_at: { $lt: stageCutoff } },
        ],
      })
      .toArray();

    for (const doc of expiredStages) {
      const stKey = doc.video_cache_stage_key || doc.b2_stage_key;
      const stProvName = doc.video_cache_stage_provider || 'b2_emergency';
      const prov = doc.user_id ? await getProviderInstanceForUser(doc.user_id, stProvName) : null;
      if (stKey && prov?.isConfigured()) {
        await prov.deleteObject(stKey).catch(() => {});
      } else if (doc.b2_stage_key && isB2Configured()) {
        await deleteB2Object(doc.b2_stage_key).catch(() => {});
      }
      await cacheCol.updateOne(
        { id: doc.id },
        { $unset: { video_cache_stage_provider: '', video_cache_stage_key: '', video_cache_stage_at: '', b2_stage_key: '', b2_stage_at: '' } }
      );
    }
  } catch (err) {
    console.warn('[VideoCache] Prune error:', err.message);
  }
}

const b2PruneTimer = setInterval(pruneExpiredVideoStageObjects, 6 * 60 * 60 * 1000);
if (typeof b2PruneTimer.unref === 'function') b2PruneTimer.unref();

async function getUserB2UsedBytes(userId) {
  const cacheCol = await col('file_metadata_cache');
  const rows = await cacheCol.find({ user_id: userId }).toArray();
  return rows.reduce(
    (acc, r) =>
      acc +
      (r.storage_backend === 'b2' ? Number(r.size || 0) : 0) +
      Number(r.b2_head_size || 0),
    0
  );
}

async function getUserB2LruUsedBytes(userId) {
  const cacheCol = await col('file_metadata_cache');
  const rows = await cacheCol.find({ user_id: userId, storage_backend: 'b2' }).toArray();
  return rows.reduce((acc, row) => acc + Number(row.size || 0), 0);
}

async function handleVideoCacheStatus(req, res) {
  try {
    const userId = String(req.authUserId || req.session?.userId || '');
    const vcCfg = await getUserVideoCacheConfig(userId);
    const b2Cfg = vcCfg.b2Fallback;
    const usedBytes = vcCfg.videoCacheAllowed
      ? vcCfg.usedBytes
      : b2Cfg.enabled
      ? await getUserB2UsedBytes(userId)
      : 0;
    const quotaBytes = vcCfg.videoCacheAllowed ? vcCfg.quotaBytes : b2Cfg.maxQuotaBytes;
    return res.json({
      enabled: vcCfg.enabled,
      videoCacheAllowed: vcCfg.videoCacheAllowed,
      usedBytes,
      quotaBytes,
      driveAccountsCount: vcCfg.driveAccounts.length,
      s3Providers: vcCfg.s3Providers,
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to read Video Cache status' });
  }
}

router.get('/b2/status', requireAuth, handleVideoCacheStatus);
router.get('/video-cache/status', requireAuth, handleVideoCacheStatus);
router.get('/agent/video-cache/status', requireAuthOrAgentDevice, handleVideoCacheStatus);

router.post('/b2/upload-init', requireAuth, async (req, res) => {
  try {
    if (!(await getEnabledProviderForUser(req.session.userId, 'b2_emergency', ['lru_cache']))) {
      return res.status(503).json({ error: 'Backblaze B2 is not assigned the LRU cache role', code: 'B2_NOT_CONFIGURED' });
    }
    const b2Cfg = await getUserB2RuntimeConfig(req.session.userId);
    if (!b2Cfg.enabled) {
      return res.status(503).json({ error: 'Backblaze B2 is disabled or not configured', code: 'B2_NOT_CONFIGURED' });
    }
    const { deviceId, volumeKey = 'internal', fileId, totalSize = 0 } = req.body || {};
    if (!deviceId || !fileId) {
      return res.status(400).json({ error: 'deviceId and fileId are required' });
    }
    const devicesCol = await col('devices');
    const own = await devicesCol.findOne({ id: String(deviceId), user_id: req.session.userId });
    if (!own) return res.status(404).json({ error: 'Device not found' });
    if (own.status === 'revoked') return res.status(403).json({ error: 'Device revoked' });

    const incoming = Math.max(0, Number(totalSize) || 0);
    const usedBytes = await getUserB2LruUsedBytes(req.session.userId);
    if (usedBytes + incoming > b2Cfg.maxQuotaBytes) {
      return res.status(507).json({
        error: 'Cloud storage quota reached (9.5 GB free cap)',
        code: 'STORAGE_QUOTA_EXCEEDED',
        usedBytes,
        quotaBytes: b2Cfg.maxQuotaBytes,
      });
    }

    const cleanFileId = String(fileId).replace(/[^A-Za-z0-9_-]/g, '');
    const objectKey = `${req.session.userId}/${deviceId}/${cleanFileId}.clde2`;
    const uploadUrl = presignB2Url({
      method: 'PUT',
      objectKey,
      expiresSec: 1800,
      overrideConfig: b2Cfg.overrideConfig,
    });

    return res.status(201).json({
      fileId: cleanFileId,
      objectKey,
      uploadUrl,
      chunkSize: 1024 * 1024,
      usedBytes,
      quotaBytes: b2Cfg.maxQuotaBytes,
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'B2 upload init failed' });
  }
});

router.post('/b2/upload-complete', requireAuth, async (req, res) => {
  try {
    if (!(await getEnabledProviderForUser(req.session.userId, 'b2_emergency', ['lru_cache']))) {
      return res.status(503).json({ error: 'Backblaze B2 is not assigned the LRU cache role', code: 'B2_NOT_CONFIGURED' });
    }
    const {
      deviceId,
      volumeKey = 'internal',
      fileId,
      parentId = 'root',
      objectKey,
      wrappedFek,
      encryptedMeta,
      keyVersion = 1,
      vaultKeyVersion = null,
      totalSize = 0,
      plainSize = 0,
      chunkSize = 1048576,
    } = req.body || {};

    if (!deviceId || !fileId || !objectKey || !wrappedFek || !encryptedMeta) {
      return res.status(400).json({ error: 'deviceId, fileId, objectKey, wrappedFek, and encryptedMeta are required' });
    }
    const devicesCol = await col('devices');
    const own = await devicesCol.findOne({ id: String(deviceId), user_id: req.session.userId });
    if (!own) return res.status(404).json({ error: 'Device not found' });

    const now = new Date();
    const cacheCol = await col('file_metadata_cache');
    await cacheCol.updateOne(
      { id: `${deviceId}:${volumeKey}:${fileId}` },
      {
        $set: {
          id: `${deviceId}:${volumeKey}:${fileId}`,
          user_id: req.session.userId,
          device_id: String(deviceId),
          volume_key: String(volumeKey),
          entry_id: String(fileId),
          parent_id: String(parentId),
          relative_path: String(objectKey),
          storage_backend: 'b2',
          b2_object_key: String(objectKey),
          is_dir: false,
          size: Number(totalSize || 0),
          plain_size: Number(plainSize || totalSize || 0),
          chunk_size: Number(chunkSize || 1048576),
          modified_at: now,
          encryption_version: 'e2ee-v2',
          key_version: Number(keyVersion || 1),
          wrapped_fek: String(wrappedFek),
          stream_header: '',
          encrypted_meta: String(encryptedMeta),
          cached_at: now,
        },
      },
      { upsert: true }
    );

    await devicesCol.updateOne({ id: String(deviceId) }, { $inc: { catalog_version: 1 } });

    return res.status(201).json({
      ok: true,
      fileId,
      storageBackend: 'b2',
      encryptionVersion: 'e2ee-v2',
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'B2 upload complete failed' });
  }
});

router.get('/b2/download-url', requireAuth, async (req, res) => {
  try {
    if (!(await getEnabledProviderForUser(req.session.userId, 'b2_emergency', ['lru_cache']))) {
      return res.status(503).json({ error: 'Backblaze B2 is not assigned the LRU cache role', code: 'B2_NOT_CONFIGURED' });
    }
    const b2Cfg = await getUserB2RuntimeConfig(req.session.userId);
    if (!b2Cfg.enabled) {
      return res.status(503).json({ error: 'Backblaze B2 is disabled or not configured', code: 'B2_NOT_CONFIGURED' });
    }
    const deviceId = String(req.query.deviceId || '');
    const volumeKey = String(req.query.volumeKey || 'internal');
    const fileId = String(req.query.fileId || '');
    const quality = String(req.query.quality || 'standard').toLowerCase(); // 'standard' | 'original'
    const mode = String(req.query.mode || '').toLowerCase(); // '' | 'continue'
    if (!deviceId || !fileId) {
      return res.status(400).json({ error: 'deviceId and fileId are required' });
    }
    const devicesCol = await col('devices');
    const own = await devicesCol.findOne({ id: deviceId, user_id: req.session.userId });
    if (!own) return res.status(404).json({ error: 'Device not found' });

    const cacheCol = await col('file_metadata_cache');
    const cached =
      (await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}` })) ||
      (await cacheCol.findOne({ device_id: deviceId, entry_id: fileId, storage_backend: 'b2' })) ||
      (await cacheCol.findOne({ user_id: req.session.userId, entry_id: fileId, storage_backend: 'b2' }));
    if (!cached || cached.storage_backend !== 'b2' || !cached.b2_object_key) {
      return res.status(404).json({ error: 'B2 file not found' });
    }

    const downloadUrl = presignB2Url({
      method: 'GET',
      objectKey: cached.b2_object_key,
      expiresSec: 3600,
      overrideConfig: b2Cfg.overrideConfig,
    });

    return res.json({
      downloadUrl,
      fileId: cached.entry_id,
      objectKey: cached.b2_object_key,
      encryptionVersion: cached.encryption_version || 'e2ee-v2',
      wrappedFek: cached.wrapped_fek,
      keyVersion: cached.key_version || 1,
      vaultKeyVersion: cached.vault_key_version || cached.key_version || 1,
      keyWrapNonce: cached.key_wrap_nonce || '',
      vaultId: cached.vault_id || '',
      chunkSize: Number(cached.chunk_size || 1048576),
      size: Number(cached.size || 0),
      plainSize: Number(cached.plain_size || cached.size || 0),
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to generate download URL' });
  }
});

// Dedicated Video Cache Init: stores Head+Tail or 360p previews ONLY on user-permitted 'video_cache' clouds
// in isolated folder 'cloudora-video-cache' (Google Drive) or prefix 'video-cache/' (S3 / B2).
async function handleHeadTailInit(req, res) {
  try {
    const userId = String(req.authUserId || req.session?.userId || '');
    const { deviceId, volumeKey = 'internal', fileId, headTailSize = 0 } = req.body || {};
    if (!deviceId || !fileId) {
      return res.status(400).json({ error: 'deviceId and fileId are required' });
    }
    const devicesCol = await col('devices');
    const own = await devicesCol.findOne({ id: String(deviceId), user_id: userId });
    if (!own) return res.status(404).json({ error: 'Device not found' });

    await pruneExpiredVideoStageObjects();
    const cleanFileId = String(fileId).replace(/[^A-Za-z0-9_-]/g, '');
    const cacheCol = await col('file_metadata_cache');
    const existing =
      (await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${cleanFileId}` })) ||
      (await cacheCol.findOne({ device_id: String(deviceId), entry_id: cleanFileId }));
    const existingVideoProvider =
      existing?.video_cache_provider ||
      (existing?.video_cache_file_id || existing?.drive_head_id ? 'gdrive' : existing?.b2_head_key ? 'b2_emergency' : '');
    let existingVideoRoleActive = false;
    if (existingVideoProvider === 'gdrive') {
      const drivesCol = await col('google_drive_accounts');
      const existingAccountId = existing.video_cache_account_id || existing.drive_account_id;
      const account = await drivesCol.findOne({ id: existingAccountId, user_id: userId });
      existingVideoRoleActive = Boolean(
        account?.enabled !== false && account?.status !== 'reauth_required' && account?.mode === 'video_cache'
      );
    } else if (existingVideoProvider) {
      existingVideoRoleActive = Boolean(
        await getEnabledProviderForUser(userId, existingVideoProvider, ['video_cache'])
      );
    }
    if (
      existingVideoRoleActive &&
      (existing?.video_cache_file_id || existing?.video_cache_key || existing?.b2_head_key)
    ) {
      return res.status(200).json({
        alreadyExists: true,
        provider: existingVideoProvider,
        fileId: cleanFileId,
        headKey: existing.video_cache_key || existing.b2_head_key || '',
        driveFileId: existing.video_cache_file_id || existing.drive_head_id || '',
        uploadUrl: '',
      });
    }

    const incoming = Math.max(0, Number(headTailSize) || 0);
    const isLegacyB2 = req.path.startsWith('/b2/');
    const target = await selectVideoCacheTarget({
      userId,
      bytesNeeded: incoming,
    });
    if (!target.ok) {
      const code = target.reason?.includes('quota') ? 'STORAGE_QUOTA_EXCEEDED' : 'VIDEO_CACHE_NOT_ENABLED';
      return res.status(isLegacyB2 && code === 'VIDEO_CACHE_NOT_ENABLED' ? 503 : 400).json({
        error: target.reason,
        code,
      });
    }

    if (target.providerName === 'gdrive' && target.driveAccount) {
      const gSession = await initiateDriveResumableUpload({
        accountDoc: target.driveAccount._doc,
        fileName: `${cleanFileId}.ht.clde2`,
        sizeBytes: incoming,
        origin: String(req.headers.origin || ''),
        folderType: 'video_cache',
      });
      return res.status(201).json({
        alreadyExists: false,
        provider: 'gdrive',
        accountId: gSession.accountId,
        driveFileId: gSession.driveFileId,
        sessionUri: gSession.sessionUri,
        folderId: gSession.folderId,
        fileId: cleanFileId,
        headKey: '',
        uploadUrl: gSession.sessionUri,
      });
    }

    const headKey = `video-cache/${userId}/${deviceId}/${cleanFileId}.ht.clde2`;
    const uploadUrl = await target.provider.presignUpload({
      objectKey: headKey,
      expiresSec: 900,
      contentLength: incoming,
    });
    return res.status(201).json({
      alreadyExists: false,
      provider: target.providerName,
      fileId: cleanFileId,
      headKey,
      uploadUrl,
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Head+Tail init failed' });
  }
}

async function handleHeadTailComplete(req, res) {
  try {
    const userId = String(req.authUserId || req.session?.userId || '');
    const {
      deviceId,
      volumeKey = 'internal',
      fileId,
      provider = '',
      driveAccountId = '',
      driveFileId = '',
      headKey = '',
      headSize = 0,
      headChunkCount = 0,
      tailChunkIndex = -1,
      isPreview = false,
      isPartialPreview = false,
    } = req.body || {};
    if (!deviceId || !fileId || (!headKey && !(driveAccountId && driveFileId))) {
      return res.status(400).json({ error: 'deviceId, fileId, and headKey (or Google Drive file coordinates) are required' });
    }
    const cacheCol = await col('file_metadata_cache');
    const existing =
      (await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}`, user_id: userId })) ||
      (await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}` })) ||
      (await cacheCol.findOne({ device_id: String(deviceId), entry_id: String(fileId) }));
    if (!existing) {
      return res.status(404).json({ error: 'File metadata not found' });
    }
    if (existing.user_id && String(existing.user_id) !== userId) {
      return res.status(403).json({ error: 'Forbidden' });
    }

    const now = new Date();
    const isDrive = provider === 'gdrive' || Boolean(driveAccountId && driveFileId);
    const resolvedProvider = isDrive ? 'gdrive' : (provider || 'b2_emergency');
    if (isDrive) {
      const drivesCol = await col('google_drive_accounts');
      const account = await drivesCol.findOne({ id: String(driveAccountId), user_id: userId });
      if (
        !account ||
        account.enabled === false ||
        account.status === 'reauth_required' ||
        account.mode !== 'video_cache'
      ) {
        return res.status(503).json({ error: 'Google Drive account is not assigned the video cache role' });
      }
    } else if (!(await getEnabledProviderForUser(userId, resolvedProvider, ['video_cache']))) {
      return res.status(503).json({ error: `${resolvedProvider} is not assigned the video cache role` });
    }
    if (!isDrive && !String(headKey).startsWith(`video-cache/${userId}/`)) {
      return res.status(403).json({ error: 'Invalid video cache object key scope' });
    }

    await cacheCol.updateOne(
      { id: existing.id },
      {
        $set: {
          video_cache_provider: resolvedProvider,
          video_cache_size: Number(headSize || 0),
          video_cache_chunks: Number(headChunkCount || 0),
          video_cache_tail_index: Number(tailChunkIndex),
          video_cache_is_preview: Boolean(isPreview),
          video_cache_is_partial_preview: Boolean(isPartialPreview),
          video_cache_last_accessed_at: now,
          ...(isDrive
            ? {
                video_cache_account_id: String(driveAccountId),
                video_cache_file_id: String(driveFileId),
                drive_head_id: String(driveFileId),
              }
            : {
                video_cache_key: String(headKey),
                ...(resolvedProvider === 'b2_emergency'
                  ? {
                      b2_head_key: String(headKey),
                      b2_head_size: Number(headSize || 0),
                      b2_head_chunks: Number(headChunkCount || 0),
                      b2_tail_chunk_index: Number(tailChunkIndex),
                      b2_is_preview: Boolean(isPreview),
                      b2_is_partial_preview: Boolean(isPartialPreview),
                      b2_last_accessed_at: now,
                    }
                  : {}),
              }),
          storage_backend: 'hybrid',
        },
      }
    );
    await invalidateUserPhotoCaches(userId);
    let vcAccountLabel = resolvedProvider;
    if (isDrive) {
      const drivesCol = await col('google_drive_accounts');
      const vcAcc = await drivesCol.findOne({ id: String(driveAccountId), user_id: userId }).catch(() => null);
      vcAccountLabel = vcAcc?.email || vcAcc?.label || String(driveAccountId);
    }
    recordFlowLog({
      userId,
      stage: 'video_cache_store',
      provider: resolvedProvider,
      accountLabel: vcAccountLabel,
      role: 'video_cache',
      deviceId: String(deviceId),
      fileId: String(fileId),
      sizeBytes: Number(headSize || 0),
      status: 'ok',
      detail: `Stored ${isPreview ? '360p preview' : 'video cache'} (${headChunkCount} chunks)`,
    }).catch(() => {});
    recordActivityEvent({
      userId,
      category: 'backup',
      action: 'video_cache_stored',
      deviceId: String(deviceId),
      provider: resolvedProvider,
      mediaKind: 'video',
      sizeBytes: Number(headSize || 0),
      itemCount: 1,
      status: 'ok',
      backupStatus: 'backed_up',
    }).catch(() => {});
    return res.json({ ok: true, provider: resolvedProvider });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Head+Tail complete failed' });
  }
}

// Stream plan: serves fast-start Head+Tail/Preview from any 'video_cache' cloud (Drive / S3 / B2)
// and stages middle chunks via an enabled S3/B2 provider (never requiring B2 if another cloud is configured).
async function handleStreamPlan(req, res) {
  try {
    const deviceId = String(req.query.deviceId || '');
    const volumeKey = String(req.query.volumeKey || 'internal');
    const fileId = String(req.query.fileId || '');
    const quality = String(req.query.quality || 'standard').toLowerCase(); // 'standard' | 'original'
    const mode = String(req.query.mode || '').toLowerCase(); // '' | 'continue'
    if (!deviceId || !fileId) {
      return res.status(400).json({ error: 'deviceId and fileId are required' });
    }

    const devicesCol = await col('devices');
    const own = await devicesCol.findOne({ id: deviceId, user_id: req.session.userId });
    if (!own) return res.status(404).json({ error: 'Device not found' });

    const cacheCol = await col('file_metadata_cache');
    const cached =
      (await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}` })) ||
      (await cacheCol.findOne({ device_id: deviceId, entry_id: fileId })) ||
      (await cacheCol.findOne({ user_id: req.session.userId, entry_id: fileId }));
    if (!cached) {
      return res.status(404).json({ error: 'File not found' });
    }

    const vcCfg = await getUserVideoCacheConfig(req.session.userId);
    const vcProv =
      cached.video_cache_provider ||
      (cached.video_cache_file_id || cached.drive_head_id ? 'gdrive' : cached.b2_head_key ? 'b2_emergency' : '');
    const vcDriveFileId = cached.video_cache_file_id || cached.drive_head_id || '';
    const vcDriveAccId = cached.video_cache_account_id || cached.drive_account_id || '';
    const vcS3Key = cached.video_cache_key || cached.b2_head_key || '';
    let activeVideoCacheHead = false;
    if (vcProv === 'gdrive' && vcDriveAccId && vcDriveFileId) {
      const drivesCol = await col('google_drive_accounts');
      const account = await drivesCol.findOne({ id: vcDriveAccId, user_id: req.session.userId });
      activeVideoCacheHead = Boolean(
        account?.enabled !== false && account?.status !== 'reauth_required' && account?.mode === 'video_cache'
      );
    } else if (vcProv && vcS3Key) {
      activeVideoCacheHead = Boolean(
        await getEnabledProviderForUser(req.session.userId, vcProv, ['video_cache'])
      );
    }
    const b2FileCacheActive =
      cached.storage_backend === 'b2' &&
      Boolean(cached.b2_object_key) &&
      Boolean(await getEnabledProviderForUser(req.session.userId, 'b2_emergency', ['lru_cache']));
    const hasStoredVc =
      (activeVideoCacheHead && Boolean(vcDriveFileId || vcS3Key)) || b2FileCacheActive;
    if (!vcCfg.enabled && !hasStoredVc) {
      return res.status(503).json({ error: 'No video cache cloud enabled or configured', code: 'VIDEO_CACHE_NOT_CONFIGURED' });
    }

    const chunkPlain = Number(cached.chunk_size || 1048576);
    const cipherChunkSize = chunkPlain + 40;
    const plainSize = Number(cached.plain_size || cached.size || 0);
    const totalChunks = plainSize <= 0 ? 1 : Math.ceil(plainSize / chunkPlain);

    const hasHead = Boolean(activeVideoCacheHead && ((vcProv === 'gdrive' && vcDriveAccId && vcDriveFileId) || vcS3Key));

    const isPreviewCached = Boolean((cached.video_cache_is_preview ?? cached.b2_is_preview) && hasHead);
    const headChunkCount = hasHead ? Number(cached.video_cache_chunks ?? cached.b2_head_chunks ?? 0) : 0;
    const tailChunkIndex = hasHead ? Number(cached.video_cache_tail_index ?? cached.b2_tail_chunk_index ?? -1) : -1;
    const isFullPlayableCache = Boolean(
      hasHead &&
        (isPreviewCached
          ? !(cached.video_cache_is_partial_preview ?? cached.b2_is_partial_preview)
          : tailChunkIndex < 0 && totalChunks > 0 && headChunkCount >= totalChunks)
    );
    const isPartialPreview = Boolean(
      hasHead &&
        (isPreviewCached
          ? (cached.video_cache_is_partial_preview ?? cached.b2_is_partial_preview)
          : !isFullPlayableCache)
    );
    const forceAgentOriginal = quality === 'original' || mode === 'continue';

    let headTailUrl = '';
    let headAccessToken = '';
    let headProvider = vcProv;

    if ((!forceAgentOriginal || !isPreviewCached) && hasHead) {
      if (vcProv === 'gdrive' && vcDriveAccId && vcDriveFileId) {
        const drivesCol = await col('google_drive_accounts');
        const acc = await drivesCol.findOne({ id: vcDriveAccId, user_id: req.session.userId });
        if (acc && acc.enabled !== false) {
          const ticket = await mintDriveDownloadTicket(acc, vcDriveFileId).catch(() => null);
          if (ticket) {
            headTailUrl = ticket.downloadUrl;
            headAccessToken = ticket.accessToken;
          }
        }
      } else if (vcS3Key) {
        const inst = await getEnabledProviderForUser(req.session.userId, vcProv, ['video_cache']);
        if (inst && inst.isConfigured()) {
          headTailUrl = await inst.presignDownload({ objectKey: vcS3Key, expiresSec: 3600 });
        }
      }
      if (headTailUrl) {
        await cacheCol.updateOne(
          { id: cached.id },
          {
            $set: {
              video_cache_last_accessed_at: new Date(),
              ...(vcProv === 'b2_emergency' ? { b2_last_accessed_at: new Date() } : {}),
            },
          }
        ).catch(() => {});
      }
    }

    // Whenever asked for standard playback and a cached file exists in video_cache, serve ONLY that cached file.
    const useCacheOnly = !forceAgentOriginal && hasHead && Boolean(headTailUrl);
    const hasTail = tailChunkIndex >= 0 && tailChunkIndex === totalChunks - 1;
    const startChunk = useCacheOnly
      ? totalChunks
      : (forceAgentOriginal && isPreviewCached) || !headTailUrl
      ? 0
      : headChunkCount;
    const endChunk = !useCacheOnly && !isPreviewCached && headTailUrl && hasTail ? totalChunks - 2 : totalChunks - 1;

    let stageUrl = '';
    let stageAccessToken = '';
    let stageProvider = '';
    let stageStartChunk = -1;
    let stageEndChunk = -1;
    let stageStatus = 'not_needed';

    if (!useCacheOnly && cached.drive_account_id && cached.drive_file_id) {
      const drivesCol = await col('google_drive_accounts');
      const dAcc = await drivesCol.findOne({ id: cached.drive_account_id, user_id: req.session.userId });
      const driveRole = cached.pinned_important ? 'important_only' : cached.cloud_cache_role || 'lru_cache';
      if (
        dAcc &&
        dAcc.enabled !== false &&
        dAcc.mode === driveRole &&
        dAcc.status !== 'reauth_required'
      ) {
        const ticket = await mintDriveDownloadTicket(dAcc, cached.drive_file_id).catch(() => null);
        if (ticket?.downloadUrl) {
          stageUrl = ticket.downloadUrl;
          stageAccessToken = ticket.accessToken || '';
          stageProvider = 'gdrive';
          stageStartChunk = 0;
          stageEndChunk = totalChunks - 1;
          stageStatus = 'ready';
        }
      }
    }
    if (!useCacheOnly && stageStatus === 'not_needed' && b2FileCacheActive) {
      const b2Cfg = vcCfg.b2Fallback;
      stageUrl = presignB2Url({ method: 'GET', objectKey: cached.b2_object_key, expiresSec: 3600, overrideConfig: b2Cfg.overrideConfig });
      stageProvider = 'b2_emergency';
      stageStatus = 'ready';
    } else if (!useCacheOnly && stageStatus === 'not_needed' && (cached.cloud_cache_provider || cached.filebase_object_key) && (cached.cloud_cache_key || cached.filebase_object_key)) {
      const lruProvName = cached.cloud_cache_provider || 'filebase';
      const lruKey = cached.cloud_cache_key || cached.filebase_object_key;
      const lruRole = cached.pinned_important ? 'important_only' : cached.cloud_cache_role || 'lru_cache';
      const lruProv = await getEnabledProviderForUser(req.session.userId, lruProvName, [lruRole]);
      if (lruProv && lruProv.isConfigured()) {
        stageUrl = await lruProv.presignDownload({ objectKey: lruKey, expiresSec: 3600 });
        stageProvider = lruProvName;
        stageStartChunk = 0;
        stageEndChunk = totalChunks - 1;
        stageStatus = 'ready';
      }
    }
    if (stageStatus === 'not_needed' && startChunk <= endChunk) {
      stageStartChunk = startChunk;
      stageEndChunk = endChunk;

      // Transient video chunks are only staged through a provider assigned the video_cache role.
      const controls = await getUserProviderControlMap(req.session.userId);
      const s3StageCandidates = ['tigris', 'dbbyte', 'filebase', 'b2_emergency']
        .filter((n) => {
          const c = controls[n];
          return c && c.enabled && c.configured && !c.disconnected && c.mode === 'video_cache';
        })
        .sort((a, b) => {
          const preferredStageProvider = cached.video_cache_stage_provider || (cached.b2_stage_key ? 'b2_emergency' : '');
          if (a === preferredStageProvider) return -1;
          if (b === preferredStageProvider) return 1;
          return controls[a].priority - controls[b].priority;
        });

      const preferredStageProvider = cached.video_cache_stage_provider || (cached.b2_stage_key ? 'b2_emergency' : '');
      const stageProvName = s3StageCandidates.includes(preferredStageProvider)
        ? preferredStageProvider
        : s3StageCandidates[0] || '';
      const stageInst = stageProvName
        ? await getEnabledProviderForUser(req.session.userId, stageProvName, ['video_cache'])
        : null;

      const stageKey = `video-stage/${req.session.userId}/${deviceId}/${cached.entry_id}.st.clde2`;
      const existingStageKey = cached.video_cache_stage_key || cached.b2_stage_key || '';
      const existingStageAt = cached.video_cache_stage_at || cached.b2_stage_at;
      const isClearedLegacyB2 = req.path.startsWith('/b2/') && !cached.b2_stage_at;
      const recentlyStaged =
        !isClearedLegacyB2 &&
        Boolean(stageInst) &&
        cached.video_cache_stage_provider === stageProvName &&
        existingStageKey === stageKey &&
        existingStageAt &&
        Date.now() - new Date(existingStageAt).getTime() < 5 * 60 * 1000;

      const presence = getDevicePresence(deviceId);
      if (!presence.connected && !recentlyStaged) {
        const jobsCol = await col('delivery_jobs');
        const stagedJob = await jobsCol.findOne({
          user_id: req.session.userId,
          dest_device_id: deviceId,
          file_id: cached.entry_id,
          status: { $in: ['STAGED', 'WAITING_FOR_AGENT', 'AGENT_CONNECTED', 'DELIVERING', 'FAILED_RETRYABLE'] },
        });
        const stagedRole = stagedJob?.provider_role || (stagedJob?.pinned_important ? 'important_only' : stagedJob?.provider === 'b2_emergency' ? 'emergency' : 'staging');
        const stagedProvider = stagedJob?.provider
          ? await getEnabledProviderForUser(req.session.userId, stagedJob.provider, [stagedRole])
          : null;
        if (stagedJob?.object_key && stagedProvider?.isConfigured()) {
          stageUrl = await stagedProvider.presignDownload({ objectKey: stagedJob.object_key, expiresSec: 3600 });
          stageStartChunk = 0;
          stageEndChunk = totalChunks - 1;
          stageStatus = 'ready';
        } else {
          stageStatus = 'agent_offline';
        }
      } else if (stageInst && stageInst.isConfigured()) {
        stageUrl = await stageInst.presignDownload({ objectKey: stageKey, expiresSec: 3600 });
        const stagePutUrl = await stageInst.presignUpload({ objectKey: stageKey, expiresSec: 900 });
        stageStatus = 'staging';
        if (!recentlyStaged) {
          const startByte = startChunk * cipherChunkSize;
          const totalCipherSize = Number(cached.size || totalChunks * cipherChunkSize);
          const endByte =
            endChunk === totalChunks - 1
              ? totalCipherSize - 1
              : (endChunk + 1) * cipherChunkSize - 1;

          await cacheCol.updateOne(
            { id: cached.id },
            {
              $set: {
                video_cache_stage_provider: stageProvName,
                video_cache_stage_key: stageKey,
                video_cache_stage_at: new Date(),
                ...(stageProvName === 'b2_emergency' ? { b2_stage_key: stageKey, b2_stage_at: new Date() } : {}),
              },
            }
          );
          sendDeviceRpc(
            deviceId,
            {
              type: MSG.STAGE_TO_B2,
              volumeKey: cached.volume_key || volumeKey,
              path: cached.relative_path || `.cloudora-vault/${cached.entry_id}.clde2`,
              fileId: cached.entry_id,
              encryptionVersion: cached.encryption_version || '',
              wrappedFek: cached.wrapped_fek || '',
              keyVersion: cached.key_version || 1,
              vaultId: cached.vault_id || '',
              vaultKeyVersion: cached.vault_key_version || cached.key_version || 1,
              keyWrapNonce: cached.key_wrap_nonce || '',
              userId: String(req.session.userId),
              uploadUrl: stagePutUrl,
              startByte,
              endByte,
            },
            180000
          ).catch(() => {});
        }
      } else {
        stageStatus = 'direct_agent_fallback';
      }
    }

    // When full original video playback is requested while Agent is connected and no persistent cloud copy exists yet,
    // also persist the full file in the background into user's configured 'agent_retrieve' cloud (Drive or S3) so it remains playable offline.
    if (forceAgentOriginal && !useCacheOnly && stageStatus !== 'ready' && isDeviceConnected(deviceId) && !cached.drive_file_id && !cached.cloud_cache_key) {
      void (async () => {
        const effVol = cached.volume_key || volumeKey;
        const flightKey = buildStageFlightKey({
          deviceId: String(deviceId),
          volumeKey: effVol,
          fileId: cached.entry_id,
          offset: 0,
          length: 0,
          purpose: Boolean(cached.pinned_important) ? 'important' : 'retrieve',
        });
        await runSingleFlightStage(flightKey, async ({ registerRequestId }) => {
          const totalSz = Number(cached.size || 0);
          const isImp = Boolean(cached.pinned_important);
          const pick = await selectAgentRetrieveTarget({
            userId: req.session.userId,
            encryptedSize: totalSz,
            isImportant: isImp,
            allowStagingFallback: !isImp,
          });
          if (!pick.ok) return null;
          const reqId = crypto.randomUUID();
          const targetName = `${cached.entry_id}.clde3`;
          registerRequestId(reqId, String(deviceId), String(req.session.userId));
          setOnDemandStageOutcome(reqId, {
            status: 'pending',
            provider: pick.providerName,
            accountLabel: pick.accountLabel || pick.providerName,
            role: pick.role || 'agent_retrieve',
            fileId: cached.entry_id,
            fileName: cached.entry_id,
          });
          if (pick.providerName === 'gdrive' && pick.driveAccount) {
            const session = await initiateDriveResumableUpload({
              accountDoc: pick.driveAccount._doc,
              fileName: targetName,
              sizeBytes: totalSz,
              origin: String(req.headers.origin || ''),
            });
            sendDeviceNotification(String(deviceId), {
              type: MSG.STAGE_TO_DRIVE_ON_DEMAND,
              requestId: reqId,
              uploadKind: 'gdrive',
              provider: 'gdrive',
              volumeKey: effVol,
              fileId: cached.entry_id,
              relativePath: cached.relative_path || `.cloudora-vault/${cached.entry_id}.clde3`,
              driveAccountId: session.accountId,
              sessionUri: session.sessionUri,
              accessToken: session.accessToken,
              offset: 0,
              length: 0,
              isSegmentedWindow: false,
              forceRestage: false,
              encryptionVersion: cached.encryption_version || '',
              wrappedFek: cached.wrapped_fek || '',
              keyVersion: cached.key_version || 1,
              vaultId: cached.vault_id || '',
              vaultKeyVersion: cached.vault_key_version || cached.key_version || 1,
              keyWrapNonce: cached.key_wrap_nonce || '',
              userId: String(req.session.userId),
            });
          } else {
            await evictOldestS3CacheObjects(req.session.userId, pick.providerName, totalSz);
            const keyFolder = isImp ? 'important' : pick.role === 'agent_retrieve' ? 'retrieve' : 'cache';
            const objectKey = `${keyFolder}/${req.session.userId}/${deviceId}/${targetName}`;
            const putUrl = await pick.provider.presignUpload({
              objectKey,
              expiresSec: 900,
              contentLength: totalSz,
            });
            sendDeviceNotification(String(deviceId), {
              type: MSG.STAGE_TO_DRIVE_ON_DEMAND,
              requestId: reqId,
              uploadKind: 's3',
              provider: pick.providerName,
              objectKey,
              uploadUrl: putUrl,
              volumeKey: effVol,
              fileId: cached.entry_id,
              relativePath: cached.relative_path || `.cloudora-vault/${cached.entry_id}.clde3`,
              offset: 0,
              length: 0,
              isSegmentedWindow: false,
              forceRestage: false,
              encryptionVersion: cached.encryption_version || '',
              wrappedFek: cached.wrapped_fek || '',
              keyVersion: cached.key_version || 1,
              vaultId: cached.vault_id || '',
              vaultKeyVersion: cached.vault_key_version || cached.key_version || 1,
              keyWrapNonce: cached.key_wrap_nonce || '',
              userId: String(req.session.userId),
            });
          }
          return { ok: true, requestId: reqId };
        }).catch(() => null);
      })();
    }

    return res.json({
      fileId: cached.entry_id,
      encryptionVersion: cached.encryption_version || 'e2ee-v2',
      wrappedFek: cached.wrapped_fek,
      keyVersion: cached.key_version || 1,
      vaultId: cached.vault_id || '',
      vaultKeyVersion: cached.vault_key_version || cached.key_version || 1,
      keyWrapNonce: cached.key_wrap_nonce || '',
      plainSize,
      cipherSize: Number(cached.size || 0),
      chunkPlainSize: chunkPlain,
      totalChunks: useCacheOnly ? headChunkCount : totalChunks,
      mode: useCacheOnly ? 'preview_only' : 'full',
      cacheOnly: useCacheOnly,
      isPreview: forceAgentOriginal ? false : isPreviewCached,
      isPartialPreview: useCacheOnly ? isPartialPreview : false,
      headProvider,
      headTailUrl,
      ...(headAccessToken ? { headAccessToken } : {}),
      headChunkCount,
      tailChunkIndex,
      stageUrl,
      ...(stageAccessToken ? { stageAccessToken } : {}),
      ...(stageProvider ? { stageProvider } : {}),
      stageStartChunk,
      stageEndChunk,
      stageStatus,
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to build stream plan' });
  }
}

async function handleStageDone(req, res) {
  try {
    const { deviceId, volumeKey = 'internal', fileId } = req.body || {};
    if (!deviceId || !fileId) {
      return res.status(400).json({ error: 'deviceId and fileId are required' });
    }
    const cacheCol = await col('file_metadata_cache');
    const cached =
      (await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}` })) ||
      (await cacheCol.findOne({ device_id: String(deviceId), entry_id: String(fileId) }));
    const stKey = cached?.video_cache_stage_key || cached?.b2_stage_key || '';
    if (stKey) {
      const provName = cached.video_cache_stage_provider || 'b2_emergency';
      const prov = await getProviderInstanceForUser(req.session.userId, provName);
      if (prov && prov.isConfigured()) {
        await prov.deleteObject(stKey).catch(() => {});
      } else if (cached.b2_stage_key) {
        await deleteB2Object(cached.b2_stage_key).catch(() => {});
      }
      await cacheCol.updateOne(
        { id: cached.id },
        { $unset: { video_cache_stage_provider: '', video_cache_stage_key: '', video_cache_stage_at: '', b2_stage_key: '', b2_stage_at: '' } }
      );
    }
    return res.json({ ok: true });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to clean stage object' });
  }
}

router.post('/b2/headtail-init', requireAuth, handleHeadTailInit);
router.post('/video-cache/headtail-init', requireAuth, handleHeadTailInit);
router.post('/agent/video-cache/headtail-init', requireAuthOrAgentDevice, handleHeadTailInit);
router.post('/b2/headtail-complete', requireAuth, handleHeadTailComplete);
router.post('/video-cache/headtail-complete', requireAuth, handleHeadTailComplete);
router.post('/agent/video-cache/headtail-complete', requireAuthOrAgentDevice, handleHeadTailComplete);
router.put('/video-cache/proxy-upload', requireAuth, async (req, res) => {
  const proxySizeBytes = Number(req.headers['content-length'] || 0);
  if (
    config.maxRenderFileRelayBytes === 0 ||
    !Number.isSafeInteger(proxySizeBytes) ||
    proxySizeBytes <= 0 ||
    proxySizeBytes > config.maxRenderFileRelayBytes
  ) {
    return res.status(409).json({
      error: 'Proxy uploads through the application server are disabled. Upload directly to the configured cloud provider.',
      code: 'DIRECT_TRANSFER_REQUIRED',
    });
  }
  try {
    const userId = String(req.session.userId || '');
    const providerName = String(req.query.provider || '').trim();
    const headKey = String(req.query.headKey || '').trim();
    if (!providerName || !headKey) {
      return res.status(400).json({ error: 'provider and headKey query params are required' });
    }
    if (!headKey.startsWith(`video-cache/${userId}/`)) {
      return res.status(403).json({ error: 'Invalid video cache object key scope' });
    }
    const provider = await getEnabledProviderForUser(userId, providerName, ['video_cache']);
    if (!provider || !provider.isConfigured()) {
      return res.status(503).json({ error: `${providerName} is disabled or not configured` });
    }
    const uploadUrl = await provider.presignUpload({
      objectKey: headKey,
      expiresSec: 900,
      contentLength: Number(req.headers['content-length'] || 0) || undefined,
    });
    const headers = { 'Content-Type': 'application/octet-stream' };
    if (req.headers['content-length']) {
      headers['Content-Length'] = String(req.headers['content-length']);
    }
    const upRes = await fetch(uploadUrl, {
      method: 'PUT',
      headers,
      body: req,
      duplex: 'half',
    });
    if (!upRes.ok) {
      const txt = await upRes.text().catch(() => '');
      return res.status(upRes.status).json({ error: txt || `Upstream video cache upload failed (${upRes.status})` });
    }
    return res.json({ ok: true, provider: providerName, headKey });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Video cache proxy upload failed' });
  }
});
router.get('/b2/stream-plan', requireAuth, handleStreamPlan);
router.get('/video-cache/stream-plan', requireAuth, handleStreamPlan);
router.get('/drive-proxy', requireAuth, async (req, res) => {
  try {
    const userId = String(req.session.userId || '');
    const driveFileId = String(req.query.driveFileId || '').trim();
    if (!driveFileId) {
      return res.status(400).json({ error: 'driveFileId is required' });
    }
    const cacheCol = await col('file_metadata_cache');
    const drivesCol = await col('google_drive_accounts');
    const doc = await cacheCol.findOne({
      user_id: userId,
      $or: [
        { drive_file_id: driveFileId },
        { video_cache_file_id: driveFileId },
        { drive_head_id: driveFileId },
        { thumb_pack_drive_id: driveFileId },
        { drive_thumb_id: driveFileId },
      ],
    });
    let relaySize = doc ? Number(doc.size) : null;
    let candidateAccIds = [];
    let requiredDriveRole = '';
    if (doc) {
      if (doc.thumb_pack_drive_id === driveFileId || doc.drive_thumb_id === driveFileId) {
        candidateAccIds = [doc.drive_thumb_account_id || doc.drive_account_id].filter(Boolean);
        requiredDriveRole = 'lru_cache';
      } else if (doc.video_cache_file_id === driveFileId || doc.drive_head_id === driveFileId) {
        candidateAccIds = [doc.video_cache_account_id || doc.drive_account_id].filter(Boolean);
        requiredDriveRole = 'video_cache';
      } else if (doc.drive_file_id === driveFileId) {
        candidateAccIds = [doc.drive_account_id].filter(Boolean);
        requiredDriveRole = getCloudCacheRole(doc);
      }
    } else {
      const jobsCol = await col('delivery_jobs');
      const job = await jobsCol.findOne({ user_id: userId, drive_file_id: driveFileId });
      if (job?.drive_account_id) {
        candidateAccIds.push(job.drive_account_id);
        requiredDriveRole = getDeliveryJobRole(job);
        relaySize = Number(job.encrypted_size || job.total_size || 0);
      }
    }
    if (!requiredDriveRole || candidateAccIds.length === 0) {
      return res.status(404).json({ error: 'Google Drive file is not available for its assigned role' });
    }
    if (renderRelayDenied(relaySize)) return renderRelayDeniedResponse(res);

    const allUserAccounts = await drivesCol.find({ user_id: userId }).toArray();
    if (allUserAccounts.length === 0) {
      return res.status(404).json({ error: 'No Google Drive accounts linked' });
    }
    const orderedAccounts = candidateAccIds
      .map((id) => allUserAccounts.find((a) => a.id === id))
      .filter(
        (a) =>
          a &&
          a.enabled !== false &&
          a.mode === requiredDriveRole &&
          a.status !== 'reauth_required'
      );

    const rangeHdr = req.headers.range ? String(req.headers.range) : '';
    let lastStatus = 502;
    for (const acc of orderedAccounts) {
      const ticket = await mintDriveDownloadTicket(acc, driveFileId).catch(() => null);
      if (!ticket?.downloadUrl || !ticket?.accessToken) continue;
      const upstream = await fetch(ticket.downloadUrl, {
        headers: {
          Authorization: `Bearer ${ticket.accessToken}`,
          ...(rangeHdr ? { Range: rangeHdr } : {}),
        },
      }).catch(() => null);
      if (!upstream) continue;
      if (upstream.status === 206 || (!rangeHdr && upstream.ok)) {
        res.status(upstream.status);
        res.setHeader('Content-Type', upstream.headers.get('content-type') || 'application/octet-stream');
        res.setHeader('Cache-Control', 'no-store');
        if (rangeHdr) res.setHeader('Accept-Ranges', 'bytes');
        const cl = upstream.headers.get('content-length');
        const cr = upstream.headers.get('content-range');
        if (cl) res.setHeader('Content-Length', cl);
        if (cr) res.setHeader('Content-Range', cr);
        if (!upstream.body) return res.end();
        const { Readable } = await import('stream');
        return Readable.fromWeb(upstream.body).pipe(res);
      }
      if (rangeHdr && upstream.status === 200) {
        await upstream.body?.cancel();
        lastStatus = 502;
        continue;
      }
      lastStatus = upstream.status;
      if (upstream.status !== 401 && upstream.status !== 403 && upstream.status !== 404) break;
    }
    return res.status(lastStatus).json({ error: `Google Drive proxy failed (${lastStatus})` });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Drive proxy download failed' });
  }
});
router.post('/b2/stage-done', requireAuth, handleStageDone);
router.post('/video-cache/stage-done', requireAuth, handleStageDone);

/**
 * Source resolution (file payloads stay off Render):
 *   1. Direct Google Drive (`gdrive_direct`) when cached or pinned
 *   2. Direct S3 cache (`s3_direct`) if stored in Filebase/B2
 *   3. Online agent for on-demand cloud staging when no cloud copy exists
 */
router.post('/resolve-source', requireAuth, async (req, res) => {
  try {
    const { deviceId, volumeKey = 'internal', fileId, queueIfOffline = false, skipCloudCache = false } = req.body || {};
    if (!deviceId || !fileId) {
      return res.status(400).json({ error: 'deviceId and fileId are required' });
    }
    const devicesCol = await col('devices');
    const dev = await devicesCol.findOne({ id: String(deviceId), user_id: req.session.userId });
    if (!dev) return res.status(404).json({ error: 'Device not found' });

    const cacheCol = await col('file_metadata_cache');
    const cached =
      (await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}` })) ||
      (await cacheCol.findOne({ device_id: String(deviceId), entry_id: String(fileId) }));
    if (!cached) {
      return res.status(404).json({ error: 'File metadata not found' });
    }

    const baseEnvelope = {
      fileId: cached.entry_id,
      volumeKey: cached.volume_key || volumeKey,
      encryptionVersion: cached.encryption_version || 'e2ee-v3',
      wrappedFek: cached.wrapped_fek || '',
      keyVersion: Number(cached.key_version || 1),
      vaultKeyVersion: Number(cached.vault_key_version || cached.key_version || 1),
      keyWrapNonce: cached.key_wrap_nonce || '',
      vaultId: cached.vault_id || '',
      frameSize: Number(cached.frame_size || cached.chunk_size || 0),
      integrityHash: cached.integrity_hash || '',
      streamHeader: cached.stream_header || '',
      encryptedMeta: cached.encrypted_meta || '',
      size: Number(cached.size || 0),
      plainSize: Number(cached.plain_size || cached.size || 0),
      pinnedImportant: Boolean(cached.pinned_important),
    };

    // Tier 1: Directly in Google Drive Pool (Important or LRU-cached)
    if (!skipCloudCache && cached.drive_account_id && cached.drive_file_id) {
      const drivesCol = await col('google_drive_accounts');
      const acc = await drivesCol.findOne({ id: cached.drive_account_id, user_id: req.session.userId });
      if (
        acc &&
        acc.enabled !== false &&
        acc.mode === getCloudCacheRole(cached) &&
        acc.status !== 'reauth_required'
      ) {
        const ticket = await mintDriveDownloadTicket(acc, cached.drive_file_id);
        await cacheCol.updateOne(
          { id: cached.id },
          { $set: { drive_last_accessed_at: new Date() } }
        ).catch(() => {});
        recordFlowLog({
          userId: req.session.userId,
          direction: 'cloud_to_client',
          stage: 'cache_hit',
          provider: 'gdrive',
          accountLabel: acc.email || acc.label || acc.id,
          role: acc.mode || 'lru_cache',
          deviceId: String(deviceId),
          fileId: cached.entry_id,
          sizeBytes: Number(cached.drive_size || cached.size || 0),
          status: 'ok',
          detail: 'Served directly from Google Drive',
        }).catch(() => {});
        return res.json({
          ...baseEnvelope,
          mode: 'gdrive_direct',
          provider: 'gdrive',
          driveAccountId: ticket.accountId,
          driveFileId: ticket.driveFileId,
          downloadUrl: ticket.downloadUrl,
          accessToken: ticket.accessToken,
        });
      }
    }

    // Tier 1B: Cached in any user-permitted S3 cloud (Tigris / DBByte / Filebase / B2)
    const cacheS3ProvName = cached.cloud_cache_provider || (cached.filebase_object_key ? 'filebase' : '');
    const cacheS3Key = cached.cloud_cache_key || cached.filebase_object_key || '';
    if (!skipCloudCache && cacheS3ProvName && cacheS3Key) {
      const cacheRole = getCloudCacheRole(cached);
      const s3Prov = await getEnabledProviderForUser(req.session.userId, cacheS3ProvName, [cacheRole]);
      if (s3Prov) {
        const s3Ctrls = await getUserProviderControlMap(req.session.userId).catch(() => ({}));
        const s3Role = cacheRole;
        const downloadUrl = await s3Prov.presignDownload({ objectKey: cacheS3Key, expiresSec: 900 });
        await cacheCol
          .updateOne(
            { id: cached.id },
            {
              $set: {
                cloud_cache_last_accessed_at: new Date(),
                ...(cacheS3ProvName === 'filebase' ? { filebase_last_accessed_at: new Date() } : {}),
              },
            }
          )
          .catch(() => {});
        recordFlowLog({
          userId: req.session.userId,
          direction: 'cloud_to_client',
          stage: 'cache_hit',
          provider: cacheS3ProvName,
          accountLabel: cacheS3ProvName,
          role: s3Role,
          deviceId: String(deviceId),
          fileId: cached.entry_id,
          sizeBytes: Number(cached.cloud_cache_size || cached.size || 0),
          status: 'ok',
          detail: `Served directly from ${cacheS3ProvName}`,
        }).catch(() => {});
        return res.json({
          ...baseEnvelope,
          mode: 's3_direct',
          provider: cacheS3ProvName,
          downloadUrl,
        });
      }
    }

    // Tier 1C: Active staged delivery job waiting in Cloud -> serve directly from Cloud without touching device
    const jobsCol = await col('delivery_jobs');
    const stagedJob = await jobsCol.findOne({
      user_id: req.session.userId,
      dest_device_id: String(deviceId),
      file_id: String(fileId),
      status: { $in: ['STAGED', 'WAITING_FOR_AGENT', 'AGENT_CONNECTED', 'DELIVERING', 'FAILED_RETRYABLE'] },
    });
    if (stagedJob?.provider === 'gdrive' && stagedJob.drive_account_id && stagedJob.drive_file_id) {
      const drivesCol = await col('google_drive_accounts');
      const acc = await drivesCol.findOne({ id: stagedJob.drive_account_id, user_id: req.session.userId });
      if (
        acc &&
        acc.enabled !== false &&
        acc.mode === getDeliveryJobRole(stagedJob) &&
        acc.status !== 'reauth_required'
      ) {
        const ticket = await mintDriveDownloadTicket(acc, stagedJob.drive_file_id);
        return res.json({
          ...baseEnvelope,
          mode: 'gdrive_direct',
          provider: 'gdrive',
          driveAccountId: ticket.accountId,
          driveFileId: ticket.driveFileId,
          downloadUrl: ticket.downloadUrl,
          accessToken: ticket.accessToken,
        });
      }
    } else if (stagedJob?.object_key && stagedJob.provider) {
      const stProv = await getEnabledProviderForUser(req.session.userId, stagedJob.provider, [
        getDeliveryJobRole(stagedJob),
      ]);
      if (stProv) {
        const downloadUrl = await stProv.presignDownload({ objectKey: stagedJob.object_key, expiresSec: 900 });
        return res.json({
          ...baseEnvelope,
          mode: 's3_direct',
          provider: stagedJob.provider,
          downloadUrl,
        });
      }
    }

    // Optional instant video head+tail ticket in Drive while Agent prepares full stream
    let headTicket = null;
    if (cached.drive_account_id && cached.drive_head_id) {
      const drivesCol = await col('google_drive_accounts');
      const acc = await drivesCol.findOne({ id: cached.drive_account_id, user_id: req.session.userId });
      if (acc && acc.enabled !== false && acc.mode === 'video_cache' && acc.status !== 'reauth_required') {
        headTicket = await mintDriveDownloadTicket(acc, cached.drive_head_id).catch(() => null);
      }
    }

    // Tier 2: File was evicted from Drive / only on Agent Phone -> Check Online Agent P2P & On-Demand Drive
    const online = isDeviceConnected(String(deviceId));
    if (online) {
      const endpoints = getDeviceDirectEndpoints(String(deviceId));
      const fileSize = Number(cached.size || 0);
      const canWholePlan = await canStageAgentRetrieve(req.session.userId, fileSize, {
        isImportant: Boolean(cached.pinned_important),
        allowStagingFallback: !cached.pinned_important,
      });
      const canWindow =
        !canWholePlan.ok &&
        fileSize > 16 * 1024 * 1024 &&
        ((await canStageAgentRetrieve(req.session.userId, Math.min(64 * 1024 * 1024, fileSize), {
          isImportant: Boolean(cached.pinned_important),
          allowStagingFallback: !cached.pinned_important,
        })).ok ||
          (await canStageAgentRetrieve(req.session.userId, 16 * 1024 * 1024, {
            isImportant: Boolean(cached.pinned_important),
            allowStagingFallback: !cached.pinned_important,
          })).ok);
      const canStageToDrive = Boolean(canWholePlan.ok || canWindow);
      let directToken = null;
      if (endpoints.directUrl && endpoints.directSecret) {
        const exp = Date.now() + 10 * 60 * 1000;
        const sig = crypto
          .createHmac('sha256', endpoints.directSecret)
          .update(`${String(fileId)}:${String(volumeKey)}:${exp}`)
          .digest('hex');
        directToken = `${exp}.${sig}`;
      }
      return res.json({
        ...baseEnvelope,
        mode: 'agent_online',
        tailscaleIp: endpoints.tailscaleIp,
        directUrl: endpoints.directUrl,
        ...(directToken ? { directToken } : {}),
        canStageToDrive,
        canStageToCloud: canStageToDrive,
        selectedProvider: canWholePlan.ok ? canWholePlan.providerName : null,
        selectedAccountLabel: canWholePlan.ok ? canWholePlan.accountLabel : null,
        selectedRole: canWholePlan.ok ? canWholePlan.role : null,
        headTicket,
        serverRelayAvailable: config.maxRenderFileRelayBytes > 0,
      });
    }

    // Agent offline & not cached in Drive
    if (queueIfOffline) {
      await cacheCol.updateOne({ id: cached.id }, { $set: { fetch_when_online: true } });
    }
    return res.status(200).json({
      ...baseEnvelope,
      mode: 'offline_unavail',
      queuedForReconnect: Boolean(queueIfOffline),
      headTicket,
      message: 'Device is offline and this file was evicted from Google Drive cache.',
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to resolve source' });
  }
});

/**
 * Triggers Agent to upload an evicted/phone-only E2EE file directly to Google Drive scratch/cache
 * so Browser/Client downloads directly from googleapis.com (0 file bytes through Render).
 * Supports Sliding-Window segmented push when fileSize > remaining Drive free headroom.
 */
router.post('/on-demand-stage', requireAuth, async (req, res) => {
  try {
    const {
      deviceId,
      volumeKey = 'internal',
      fileId,
      offset = 0,
      length = 0,
      purpose = 'cache',
      forceRestage = false,
      missingOnCloud = false,
    } = req.body || {};
    if (!deviceId || !fileId) {
      return res.status(400).json({ error: 'deviceId and fileId are required' });
    }
    const cacheCol = await col('file_metadata_cache');
    const cached =
      (await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}` })) ||
      (await cacheCol.findOne({ user_id: req.session.userId, device_id: String(deviceId), entry_id: String(fileId) }));
    if (!cached) return res.status(404).json({ error: 'File metadata not found' });

    const totalSize = Number(cached.size || 0);
    const segmentSize = Number(length || 0);
    const effectiveVol = cached.volume_key || volumeKey;
    const isImportantPull = purpose === 'important' || Boolean(cached.pinned_important);

    if (forceRestage && missingOnCloud) {
      await cacheCol.updateOne(
        { id: cached.id },
        {
          $unset: {
            drive_account_id: '',
            drive_file_id: '',
            drive_size: '',
            drive_last_accessed_at: '',
            cloud_cache_provider: '',
            cloud_cache_key: '',
            cloud_cache_size: '',
            cloud_cache_last_accessed_at: '',
            filebase_object_key: '',
            filebase_size: '',
            filebase_last_accessed_at: '',
          },
          $set: {
            storage_backend: 'agent',
            ...(cached.pinned_important ? { pin_pending_stage: true } : {}),
            catalog_bumped_at: new Date(),
          },
        }
      ).catch(() => {});
    }

    const readyEnvelope = {
      encryptionVersion: cached.encryption_version || '',
      wrappedFek: cached.wrapped_fek || '',
      keyVersion: Number(cached.key_version || 1),
      vaultId: cached.vault_id || '',
      keyWrapNonce: cached.key_wrap_nonce || '',
      vaultKeyVersion: Number(cached.vault_key_version || cached.key_version || 1),
      frameSize: Number(cached.frame_size || cached.chunk_size || 0),
      streamHeader: String(cached.stream_header || ''),
    };

    // Fast path: if file is already staged/cached in Cloud and caller did not ask to force-restage,
    // return a fresh direct download ticket immediately without uploading from Agent again.
    if (!forceRestage && segmentSize === 0 && Number(offset || 0) === 0) {
      if (cached.drive_account_id && cached.drive_file_id) {
        const drivesCol = await col('google_drive_accounts');
        const acc = await drivesCol.findOne({ id: cached.drive_account_id, user_id: req.session.userId });
        if (
          acc &&
          acc.enabled !== false &&
          acc.mode === getCloudCacheRole(cached) &&
          acc.status !== 'reauth_required'
        ) {
          const ticket = await mintDriveDownloadTicket(acc, cached.drive_file_id);
          const readyReqId = crypto.randomUUID();
          const accLabel = acc.email || acc.label || acc.id;
          setOnDemandStageOutcome(readyReqId, {
            status: 'ready',
            mode: 'gdrive_direct',
            provider: 'gdrive',
            accountLabel: accLabel,
            role: acc.mode || 'agent_retrieve',
            downloadUrl: ticket.downloadUrl,
            accessToken: ticket.accessToken,
            driveFileId: ticket.driveFileId,
            ...readyEnvelope,
          });
          return res.status(200).json({
            ok: true,
            alreadyReady: true,
            requestId: readyReqId,
            mode: 'gdrive_direct',
            provider: 'gdrive',
            accountLabel: accLabel,
            role: acc.mode || 'agent_retrieve',
            driveAccountId: ticket.accountId,
            driveFileId: ticket.driveFileId,
            downloadUrl: ticket.downloadUrl,
            accessToken: ticket.accessToken,
            isSegmentedWindow: false,
            offset: 0,
            length: 0,
            totalSize,
            ...readyEnvelope,
          });
        }
      }
      const cacheS3ProvName = cached.cloud_cache_provider || (cached.filebase_object_key ? 'filebase' : '');
      const cacheS3Key = cached.cloud_cache_key || cached.filebase_object_key || '';
      if (cacheS3ProvName && cacheS3Key) {
        const cacheRole = getCloudCacheRole(cached);
        const s3Prov = await getEnabledProviderForUser(req.session.userId, cacheS3ProvName, [cacheRole]);
        if (s3Prov) {
          const s3Role = cacheRole;
          const dlUrl = await s3Prov.presignDownload({ objectKey: cacheS3Key, expiresSec: 900 });
          const readyReqId = crypto.randomUUID();
          setOnDemandStageOutcome(readyReqId, {
            status: 'ready',
            mode: 's3_direct',
            provider: cacheS3ProvName,
            accountLabel: cacheS3ProvName,
            role: s3Role,
            downloadUrl: dlUrl,
            accessToken: '',
            ...readyEnvelope,
          });
          return res.status(200).json({
            ok: true,
            alreadyReady: true,
            requestId: readyReqId,
            mode: 's3_direct',
            provider: cacheS3ProvName,
            accountLabel: cacheS3ProvName,
            role: s3Role,
            objectKey: cacheS3Key,
            downloadUrl: dlUrl,
            accessToken: '',
            isSegmentedWindow: false,
            offset: 0,
            length: 0,
            totalSize,
            ...readyEnvelope,
          });
        }
      }
    }

    if (!isDeviceConnected(String(deviceId))) {
      return res.status(503).json({ error: 'Agent phone is offline', code: 'DEVICE_NOT_CONNECTED' });
    }

    const flightKey = buildStageFlightKey({
      deviceId: String(deviceId),
      volumeKey: effectiveVol,
      fileId: cached.entry_id,
      offset: Number(offset || 0),
      length: segmentSize,
      purpose: isImportantPull ? 'important' : 'retrieve',
    });

    const stageResult = await runSingleFlightStage(flightKey, async ({ registerRequestId }) => {
      const neededBytes = segmentSize > 0 ? segmentSize : totalSize;

      // Select target across Google Drive OR S3 providers strictly honoring user's settings, priority & dedicated roles
      let pick = await selectAgentRetrieveTarget({
        userId: req.session.userId,
        encryptedSize: neededBytes,
        isImportant: isImportantPull,
        allowStagingFallback: !isImportantPull,
      });

      // Sliding-Window Fallback for Drive if full file > free + scratch space
      let isSegmentedWindow = false;
      let effectiveLength = segmentSize;
      if (!pick.ok && segmentSize === 0 && totalSize > 16 * 1024 * 1024) {
        for (const candidateWindow of [64 * 1024 * 1024, 16 * 1024 * 1024]) {
          if (totalSize <= candidateWindow) continue;
          const winPick = await pickDriveAccountForWrite(req.session.userId, candidateWindow, {
            purpose: isImportantPull ? 'important' : 'agent_retrieve',
            allowScratchZone: true,
          });
          if (winPick.ok) {
            pick = {
              ok: true,
              providerName: 'gdrive',
              driveAccount: winPick.account,
              role: winPick.account.mode,
              accountLabel: winPick.account.email || winPick.account.label || 'Google Drive',
            };
            isSegmentedWindow = true;
            effectiveLength = candidateWindow;
            break;
          }
        }
      }

      if (!pick.ok) {
        recordFlowLog({
          userId: req.session.userId,
          direction: 'agent_to_cloud',
          stage: 'on_demand_retrieve',
          provider: isImportantPull ? 'important_only' : 'agent_retrieve',
          accountLabel: '',
          role: isImportantPull ? 'important_only' : 'agent_retrieve',
          deviceId: String(deviceId),
          fileId: String(fileId),
          sizeBytes: neededBytes,
          status: 'failed',
          detail: `[INSUFFICIENT_CLOUD_STORAGE] ${pick.reason}`,
        }).catch(() => {});
        throw Object.assign(new Error(pick.reason), { status: 507, code: 'INSUFFICIENT_CLOUD_STORAGE' });
      }

      const reqId = crypto.randomUUID();
      const targetName = isSegmentedWindow
        ? `${cached.entry_id}_seg_${Number(offset)}.part`
        : `${cached.entry_id}.clde3`;
      const sizeToStage = effectiveLength > 0 ? effectiveLength : totalSize;

      registerRequestId(reqId, String(deviceId), String(req.session.userId));
      setOnDemandStageOutcome(reqId, {
        status: 'pending',
        provider: pick.providerName,
        accountLabel: pick.accountLabel || pick.providerName,
        role: pick.role || (isImportantPull ? 'important_only' : 'agent_retrieve'),
        fileId: cached.entry_id,
        fileName: cached.entry_id,
      });

      if (pick.providerName === 'gdrive' && pick.driveAccount) {
        const session = await initiateDriveResumableUpload({
          accountDoc: pick.driveAccount._doc,
          fileName: targetName,
          sizeBytes: sizeToStage,
          origin: String(req.headers.origin || ''),
        });

        const sent = sendDeviceNotification(String(deviceId), {
          type: MSG.STAGE_TO_DRIVE_ON_DEMAND,
          requestId: reqId,
          uploadKind: 'gdrive',
          provider: 'gdrive',
          volumeKey: effectiveVol,
          fileId: cached.entry_id,
          relativePath: cached.relative_path || `.cloudora-vault/${cached.entry_id}.clde3`,
          driveAccountId: session.accountId,
          sessionUri: session.sessionUri,
          accessToken: session.accessToken,
          offset: Number(offset || 0),
          length: effectiveLength,
          isSegmentedWindow,
          forceRestage: Boolean(forceRestage),
          encryptionVersion: cached.encryption_version || '',
          wrappedFek: cached.wrapped_fek || '',
          keyVersion: cached.key_version || 1,
          vaultId: cached.vault_id || '',
          vaultKeyVersion: cached.vault_key_version || cached.key_version || 1,
          keyWrapNonce: cached.key_wrap_nonce || '',
          userId: String(req.session.userId),
        });
        if (!sent) {
          setOnDemandStageOutcome(reqId, { status: 'error', error: 'Agent disconnected before staging began' });
          recordFlowLog({
            userId: req.session.userId,
            direction: 'agent_to_cloud',
            stage: 'on_demand_retrieve',
            provider: 'gdrive',
            accountLabel: pick.accountLabel || '',
            role: pick.role || 'agent_retrieve',
            deviceId: String(deviceId),
            fileId: String(fileId),
            status: 'failed',
            detail: '[DEVICE_NOT_CONNECTED] Failed to reach Agent socket',
          }).catch(() => {});
          throw Object.assign(new Error('Agent device is offline or unreachable over WebSocket'), {
            status: 503,
            code: 'DEVICE_NOT_CONNECTED',
          });
        }

        return {
          ok: true,
          requestId: reqId,
          provider: 'gdrive',
          accountLabel: pick.accountLabel,
          role: pick.role,
          driveAccountId: session.accountId,
          isSegmentedWindow,
          offset: Number(offset || 0),
          length: effectiveLength,
          totalSize,
        };
      }

      // S3 provider (Tigris / DBByte / Filebase / B2)
      await evictOldestS3CacheObjects(req.session.userId, pick.providerName, sizeToStage);
      const keyFolder = isImportantPull ? 'important' : pick.role === 'agent_retrieve' ? 'retrieve' : 'cache';
      const objectKey = `${keyFolder}/${req.session.userId}/${deviceId}/${targetName}`;
      const putUrl = await pick.provider.presignUpload({
        objectKey,
        expiresSec: 900,
        contentLength: sizeToStage,
      });
      const sent = sendDeviceNotification(String(deviceId), {
        type: MSG.STAGE_TO_DRIVE_ON_DEMAND,
        requestId: reqId,
        uploadKind: 's3',
        provider: pick.providerName,
        objectKey,
        uploadUrl: putUrl,
        volumeKey: effectiveVol,
        fileId: cached.entry_id,
        relativePath: cached.relative_path || `.cloudora-vault/${cached.entry_id}.clde3`,
        offset: Number(offset || 0),
        length: effectiveLength,
        isSegmentedWindow,
        forceRestage: Boolean(forceRestage),
        encryptionVersion: cached.encryption_version || '',
        wrappedFek: cached.wrapped_fek || '',
        keyVersion: cached.key_version || 1,
        vaultId: cached.vault_id || '',
        vaultKeyVersion: cached.vault_key_version || cached.key_version || 1,
        keyWrapNonce: cached.key_wrap_nonce || '',
        userId: String(req.session.userId),
      });
      if (!sent) {
        throw Object.assign(new Error('Failed to contact Agent socket'), {
          status: 503,
          code: 'DEVICE_NOT_CONNECTED',
        });
      }

      return {
        ok: true,
        requestId: reqId,
        provider: pick.providerName,
        accountLabel: pick.accountLabel,
        role: pick.role,
        objectKey,
        isSegmentedWindow,
        offset: Number(offset || 0),
        length: effectiveLength,
        totalSize,
      };
    });

    return res.status(202).json(stageResult);
  } catch (err) {
    return res.status(err.status || 500).json({
      error: err.message || 'Failed to trigger on-demand cloud push',
      ...(err.code ? { code: err.code } : {}),
    });
  }
});

// Fast status check for active on-demand staging so clients fail immediately on Agent error
router.get('/on-demand-status', requireAuth, async (req, res) => {
  const requestId = String(req.query.requestId || '');
  if (!requestId) return res.status(400).json({ error: 'requestId is required' });
  const outcome = getOnDemandStageOutcome(requestId);
  return res.json(outcome || { status: 'pending' });
});

// Called by Agent after direct upload to Google Drive or S3 finishes for on-demand/pin pull
router.post('/on-demand-complete', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const {
      deviceId,
      volumeKey = 'internal',
      fileId,
      requestId = '',
      provider = 'gdrive',
      driveAccountId = '',
      driveFileId = '',
      objectKey = '',
      size = 0,
      isSegmentedWindow = false,
      offset = 0,
      reencryptedVersion = '',
      chunkSize = 0,
    } = req.body || {};

    if (!deviceId || !fileId) {
      return res.status(400).json({ error: 'deviceId and fileId are required' });
    }

    const cacheCol = await col('file_metadata_cache');
    const prevOutcome = getOnDemandStageOutcome(requestId);
    const cacheQuery = { id: `${deviceId}:${volumeKey}:${fileId}` };
    const existingDoc =
      (await cacheCol.findOne(cacheQuery)) ||
      (await cacheCol.findOne({ device_id: String(deviceId), entry_id: String(fileId) }));
    const requiredRole = prevOutcome?.role || (existingDoc?.pinned_important ? 'important_only' : 'agent_retrieve');
    if (!['agent_retrieve', 'important_only'].includes(requiredRole)) {
      return res.status(409).json({ error: 'The on-demand transfer has no valid retrieval storage role' });
    }
    const keepV3 = existingDoc?.encryption_version === 'e2ee-v3' || Boolean(existingDoc?.vault_id && existingDoc?.key_wrap_nonce);
    const resolvedReencVer = reencryptedVersion
      ? keepV3
        ? 'e2ee-v3'
        : String(reencryptedVersion)
      : '';

    const stageEnvelope = {
      encryptionVersion: resolvedReencVer || existingDoc?.encryption_version || '',
      wrappedFek: existingDoc?.wrapped_fek || '',
      keyVersion: Number(existingDoc?.key_version || 1),
      vaultId: existingDoc?.vault_id || '',
      keyWrapNonce: existingDoc?.key_wrap_nonce || '',
      vaultKeyVersion: Number(existingDoc?.vault_key_version || existingDoc?.key_version || 1),
      frameSize:
        resolvedReencVer && Number(chunkSize) > 0
          ? Number(chunkSize)
          : Number(existingDoc?.frame_size || existingDoc?.chunk_size || 0),
      streamHeader: resolvedReencVer ? '' : String(existingDoc?.stream_header || ''),
    };

    if (provider !== 'gdrive' && objectKey) {
      const s3Prov = await getEnabledProviderForUser(req.authUserId, String(provider), [requiredRole]);
      if (!s3Prov) return res.status(503).json({ error: `Provider ${provider} is disabled or no longer assigned the ${requiredRole} role` });
      const controls = await getUserProviderControlMap(req.authUserId);
      const ctrl = controls[String(provider)];
      const dlUrl = await s3Prov.presignDownload({ objectKey: String(objectKey), expiresSec: 900 });
      const now = new Date();
      if (!isSegmentedWindow) {
        await cacheCol.updateOne(
          cacheQuery,
          {
            $set: {
              on_agent: true,
              cloud_cache_provider: String(provider),
              cloud_cache_key: String(objectKey),
              cloud_cache_role: requiredRole,
              cloud_cache_size: Number(size || 0),
              cloud_cache_last_accessed_at: now,
              ...(String(provider) === 'filebase'
                ? { filebase_object_key: String(objectKey), filebase_size: Number(size || 0), filebase_last_accessed_at: now }
                : {}),
              pin_pending_stage: false,
              fetch_when_online: false,
              storage_backend: ctrl?.mode === 'staging' ? 'staged' : 'hybrid',
              ...(resolvedReencVer ? { encryption_version: resolvedReencVer, stream_header: '', ...(Number(chunkSize) > 0 ? { chunk_size: Number(chunkSize), frame_size: Number(chunkSize) } : {}) } : {}),
            },
          }
        );
      }

      setOnDemandStageOutcome(requestId, {
        status: 'ready',
        mode: 's3_direct',
        provider: String(provider),
        accountLabel: prevOutcome?.accountLabel || String(provider),
        role: ctrl?.mode || prevOutcome?.role || 'agent_retrieve',
        downloadUrl: dlUrl,
        accessToken: '',
        ...stageEnvelope,
      });
      recordFlowLog({
        userId: req.authUserId,
        direction: 'agent_to_cloud',
        stage: prevOutcome?.stage || 'on_demand_retrieve',
        provider: String(provider),
        accountLabel: prevOutcome?.accountLabel || String(provider),
        role: ctrl?.mode || prevOutcome?.role || 'agent_retrieve',
        deviceId: String(deviceId),
        fileId: String(fileId),
        sizeBytes: Number(size || 0),
        durationMs: prevOutcome?.at ? Date.now() - prevOutcome.at : 0,
        status: 'ok',
        detail: `Staged directly Agent -> ${provider}`,
      }).catch(() => {});

      broadcastToUser(req.authUserId, {
        type: MSG.STAGE_TO_DRIVE_READY,
        requestId,
        mode: 's3_direct',
        provider: String(provider),
        deviceId: String(deviceId),
        volumeKey: String(volumeKey),
        fileId: String(fileId),
        isSegmentedWindow: Boolean(isSegmentedWindow),
        offset: Number(offset || 0),
        downloadUrl: dlUrl,
        accessToken: '',
        ...stageEnvelope,
      });
      completeStageFlightByRequestId(requestId);
      return res.json({ ok: true, mode: 's3_direct', provider: String(provider), downloadUrl: dlUrl, objectKey: String(objectKey), ...stageEnvelope });
    }

    if (!driveAccountId || !driveFileId) {
      return res.status(400).json({ error: 'driveAccountId and driveFileId (or provider and objectKey) are required' });
    }
    const drivesCol = await col('google_drive_accounts');
    const acc = await drivesCol.findOne({ id: String(driveAccountId), user_id: req.authUserId });
    if (!acc) return res.status(404).json({ error: 'Google Drive account not found' });
    if (acc.enabled === false || acc.status === 'reauth_required' || acc.mode !== requiredRole) {
      return res.status(503).json({ error: `Google Drive is disabled or no longer assigned the ${requiredRole} role` });
    }

    const ticket = await mintDriveDownloadTicket(acc, driveFileId);
    const accLabel = acc.email || acc.label || acc.id;

    if (!isSegmentedWindow) {
      await cacheCol.updateOne(
        cacheQuery,
        {
          $set: {
            on_agent: true,
            drive_account_id: String(driveAccountId),
            drive_file_id: String(driveFileId),
            cloud_cache_role: requiredRole,
            drive_size: Number(size || 0),
            drive_last_accessed_at: new Date(),
            pin_pending_stage: false,
            fetch_when_online: false,
            storage_backend: acc.mode === 'staging' ? 'staged' : 'hybrid',
            ...(resolvedReencVer ? { encryption_version: resolvedReencVer, stream_header: '', ...(Number(chunkSize) > 0 ? { chunk_size: Number(chunkSize), frame_size: Number(chunkSize) } : {}) } : {}),
          },
        }
      );
    }

    setOnDemandStageOutcome(requestId, {
      status: 'ready',
      mode: 'gdrive_direct',
      provider: 'gdrive',
      accountLabel: accLabel,
      role: acc.mode || 'agent_retrieve',
      downloadUrl: ticket.downloadUrl,
      accessToken: ticket.accessToken,
      driveFileId: ticket.driveFileId,
      ...stageEnvelope,
    });
    recordFlowLog({
      userId: req.authUserId,
      direction: 'agent_to_cloud',
      stage: prevOutcome?.stage || 'on_demand_retrieve',
      provider: 'gdrive',
      accountLabel: accLabel,
      role: acc.mode || prevOutcome?.role || 'agent_retrieve',
      deviceId: String(deviceId),
      fileId: String(fileId),
      sizeBytes: Number(size || 0),
      durationMs: prevOutcome?.at ? Date.now() - prevOutcome.at : 0,
      status: 'ok',
      detail: `Staged directly Agent -> Google Drive (${accLabel})`,
    }).catch(() => {});

    broadcastToUser(req.authUserId, {
      type: MSG.STAGE_TO_DRIVE_READY,
      requestId,
      mode: 'gdrive_direct',
      provider: 'gdrive',
      accountLabel: accLabel,
      role: acc.mode || 'agent_retrieve',
      deviceId: String(deviceId),
      volumeKey: String(volumeKey),
      fileId: String(fileId),
      isSegmentedWindow: Boolean(isSegmentedWindow),
      offset: Number(offset || 0),
      driveAccountId: ticket.accountId,
      driveFileId: ticket.driveFileId,
      downloadUrl: ticket.downloadUrl,
      accessToken: ticket.accessToken,
      ...stageEnvelope,
    });
    completeStageFlightByRequestId(requestId);

    return res.json({ ok: true, mode: 'gdrive_direct', provider: 'gdrive', downloadUrl: ticket.downloadUrl, driveFileId: ticket.driveFileId });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to finalize on-demand upload' });
  }
});

// Relay WebRTC SDP Offer / ICE Candidates between Browser/Client and Agent Phone (0 file bytes on Render)
router.post('/p2p-signal', requireAuth, async (req, res) => {
  try {
    const { deviceId, type, transferId, sdp = null, candidate = null } = req.body || {};
    if (!deviceId || ![MSG.P2P_OFFER, MSG.P2P_ICE_CANDIDATE].includes(type)) {
      return res.status(400).json({ error: 'Valid deviceId and P2P signal type are required' });
    }
    const devicesCol = await col('devices');
    const dev = await devicesCol.findOne({ id: String(deviceId), user_id: req.session.userId });
    if (!dev) return res.status(404).json({ error: 'Device not found' });

    const ok = sendDeviceNotification(String(deviceId), {
      type,
      transferId: String(transferId || ''),
      ...(sdp ? { sdp } : {}),
      ...(candidate ? { candidate } : {}),
    });
    if (!ok) return res.status(503).json({ error: 'Agent device is offline' });
    return res.json({ ok: true });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'P2P signaling relay failed' });
  }
});

export default router;
