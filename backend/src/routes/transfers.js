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
  getUserDrivePoolStats,
  initiateDriveResumableUpload,
  mintDriveDownloadTicket,
  pickDriveAccountForWrite,
} from '../services/storage/GoogleDrivePoolProvider.js';
import {
  getEnabledProviderForUser,
  getProviderInstanceForUser,
  getUserB2RuntimeConfig,
} from '../services/storage/StorageProviderRouter.js';
import { TigrisStorageProvider } from '../services/storage/TigrisStorageProvider.js';
import { logAudit } from '../utils/audit.js';
import {
  encodeBinaryFrame,
  getActiveDownloadCount,
  getDeviceAgentPubKey,
  getDeviceDirectEndpoints,
  getDevicePresence,
  isDeviceConnected,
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
      encryptionVersion: tr.encryption_version || 'e2ee-v1',
    });
  } catch (err) {
    await transfersCol.updateOne(
      { id: transferId },
      { $set: { status: 'failed', error_message: err.message, updated_at: new Date() } }
    );
    return res.status(err.status || 500).json({ error: err.message, transferId });
  }
});

export async function streamFromFilebaseCache({ res, userId, deviceId, volumeKey, fileId }) {
  if (!fileId) return false;
  const fb = await getEnabledProviderForUser(userId, 'filebase');
  if (!fb) return false;
  const cacheCol = await col('file_metadata_cache');
  const fbDoc =
    (await cacheCol.findOne({
      device_id: deviceId,
      volume_key: volumeKey,
      entry_id: fileId,
      filebase_object_key: { $exists: true, $ne: '' },
    })) ||
    (await cacheCol.findOne({
      user_id: userId,
      entry_id: fileId,
      filebase_object_key: { $exists: true, $ne: '' },
    }));
  if (!fbDoc?.filebase_object_key) return false;
  try {
    const fbUrl = await fb.presignDownload({ objectKey: fbDoc.filebase_object_key, expiresSec: 600 });
    const fbResp = await fetch(fbUrl);
    if (!fbResp.ok || !fbResp.body) return false;
    await cacheCol.updateOne({ id: fbDoc.id }, { $set: { filebase_last_accessed_at: new Date() } }).catch(() => {});
    res.setHeader('Content-Type', 'application/octet-stream');
    res.setHeader('Cache-Control', 'no-store');
    const cLen = fbResp.headers.get('content-length');
    if (cLen) res.setHeader('Content-Length', cLen);
    res.setHeader('X-Cloudora-E2EE', fbDoc.encryption_version || 'e2ee-v2');
    res.setHeader('X-Cloudora-File-Id', fbDoc.entry_id || fileId);
    res.setHeader('X-Cloudora-Wrapped-Fek', fbDoc.wrapped_fek || '');
    res.setHeader('X-Cloudora-Stream-Header', fbDoc.stream_header || '');
    res.setHeader('X-Cloudora-Key-Version', String(fbDoc.key_version || 1));
    if (fbDoc.vault_key_version) res.setHeader('X-Cloudora-Vault-Key-Version', String(fbDoc.vault_key_version));
    if (fbDoc.vault_id) res.setHeader('X-Cloudora-Vault-Id', fbDoc.vault_id);
    if (fbDoc.key_wrap_nonce) res.setHeader('X-Cloudora-Key-Wrap-Nonce', fbDoc.key_wrap_nonce);
    if (fbDoc.integrity_hash) res.setHeader('X-Cloudora-Integrity-Hash', fbDoc.integrity_hash);
    const reader = fbResp.body.getReader();
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (value) res.write(Buffer.from(value));
    }
    res.end();
    return true;
  } catch {
    return false;
  }
}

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
  const presence = getDevicePresence(deviceId);
  if (!presence.connected) {
    if (fileId && (await streamFromFilebaseCache({ res, userId, deviceId, volumeKey, fileId }))) {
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
      if (!headersSent && !res.headersSent) {
        if (fileId && (await streamFromFilebaseCache({ res, userId, deviceId, volumeKey, fileId }))) {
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
            res.setHeader('X-Cloudora-E2EE', effectiveE2ee);
            res.setHeader('X-Cloudora-File-Id', e2eeMeta.fileId || '');
            res.setHeader('X-Cloudora-Wrapped-Fek', e2eeMeta.wrappedFek || '');
            res.setHeader('X-Cloudora-Stream-Header', e2eeMeta.streamHeader || '');
            res.setHeader('X-Cloudora-Key-Version', String(e2eeMeta.keyVersion || 1));
            if (e2eeMeta.vaultKeyVersion) res.setHeader('X-Cloudora-Vault-Key-Version', String(e2eeMeta.vaultKeyVersion));
            if (e2eeMeta.vaultId) res.setHeader('X-Cloudora-Vault-Id', e2eeMeta.vaultId);
            if (e2eeMeta.keyWrapNonce) res.setHeader('X-Cloudora-Key-Wrap-Nonce', e2eeMeta.keyWrapNonce);
            if (e2eeMeta.frameSize) res.setHeader('X-Cloudora-Frame-Size', String(e2eeMeta.frameSize));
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

    sendDeviceRpc(
      deviceId,
      {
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
      },
      10000
    ).catch((err) => {
      failTransfer(err?.message || 'Failed to dispatch download request', err?.code || 'DEVICE_NOT_CONNECTED', 503);
    });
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

  if (fileId) {
    const cacheCol = await col('file_metadata_cache');
    const cached = await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}` });
    if (cached) {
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

  if (fileId) {
    const jobsCol = await col('delivery_jobs');
    const stagedJob = await jobsCol.findOne({
      user_id: req.session.userId,
      dest_device_id: deviceId,
      file_id: fileId,
      status: { $in: ['STAGED', 'WAITING_FOR_AGENT', 'AGENT_CONNECTED', 'DELIVERING', 'FAILED_RETRYABLE'] },
    });
    if (stagedJob?.object_key) {
      const provider = await getEnabledProviderForUser(req.session.userId, stagedJob.provider);
      if (provider && provider.isConfigured()) {
        try {
          const dlUrl = await provider.presignDownload({ objectKey: stagedJob.object_key, expiresSec: 600 });
          const stResp = await fetch(dlUrl);
          if (stResp.ok && stResp.body) {
            res.setHeader('Content-Type', 'application/octet-stream');
            res.setHeader('Cache-Control', 'no-store');
            const cLen = stResp.headers.get('content-length');
            if (cLen) res.setHeader('Content-Length', cLen);
            res.setHeader('X-Cloudora-E2EE', stagedJob.encryption_version || 'e2ee-v2');
            res.setHeader('X-Cloudora-File-Id', stagedJob.file_id || fileId);
            res.setHeader('X-Cloudora-Wrapped-Fek', stagedJob.wrapped_fek || '');
            res.setHeader('X-Cloudora-Stream-Header', stagedJob.stream_header || '');
            res.setHeader('X-Cloudora-Key-Version', String(stagedJob.key_version || 1));
            if (stagedJob.vault_key_version) res.setHeader('X-Cloudora-Vault-Key-Version', String(stagedJob.vault_key_version));
            if (stagedJob.vault_id) res.setHeader('X-Cloudora-Vault-Id', stagedJob.vault_id);
            if (stagedJob.key_wrap_nonce) res.setHeader('X-Cloudora-Key-Wrap-Nonce', stagedJob.key_wrap_nonce);
            if (stagedJob.frame_size) res.setHeader('X-Cloudora-Frame-Size', String(stagedJob.frame_size));
            if (stagedJob.integrity_hash) res.setHeader('X-Cloudora-Integrity-Hash', stagedJob.integrity_hash);
            const reader = stResp.body.getReader();
            while (true) {
              const { done, value } = await reader.read();
              if (done) break;
              if (value) res.write(Buffer.from(value));
            }
            res.end();
            return;
          }
        } catch {
          // Fall through to Filebase LRU cache / Agent stream
        }
      }
    }

    if (!isDeviceConnected(deviceId)) {
      if (await streamFromFilebaseCache({ res, userId: req.session.userId, deviceId, volumeKey, fileId })) {
        return;
      }
    }
  }

  return streamFileFromDevice({
    res,
    userId: req.session.userId,
    deviceId,
    volumeKey,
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

  if (fileId) {
    const cacheCol = await col('file_metadata_cache');
    const cached = await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}` });
    if (cached) {
      storagePath = cached.relative_path || `.cloudora-vault/${fileId}.clde`;
      if (cached.encryption_version === 'e2ee-v1') {
        encryptionVersion = 'e2ee-v1';
        wrappedFek = cached.wrapped_fek || '';
        streamHeader = cached.stream_header || '';
        keyVersion = cached.key_version || 1;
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

    if (!deviceId || !['internal', 'microsd'].includes(volumeKey)) {
      return res.status(400).json({ error: 'Valid deviceId and volumeKey are required' });
    }
    const isV2 = encryptionVersion === 'e2ee-v2';
    const isV3 = encryptionVersion === 'e2ee-v3';
    if (!['e2ee-v1', 'e2ee-v2', 'e2ee-v3'].includes(encryptionVersion) || !fileId || !wrappedFek || (!isV2 && !streamHeader) || !encryptedMeta) {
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
      deviceId: tr.device_id,
      eventType: 'E2EE_FILE_UPLOADED',
      ipAddress: req.ip,
      details: { volumeKey: tr.volume_key, fileId: tr.file_id, keyVersion: tr.key_version, size: completeAck.size },
    });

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

// Never delete initial B2 Head/Tail chunks by age — only evict them via LRU when B2 reaches maxQuotaBytes.
// Only clean up transient .st.clde2 objects staged by the Agent for viewing/downloading.
async function pruneExpiredB2Objects() {
  if (!isB2Configured()) return;
  try {
    const cacheCol = await col('file_metadata_cache');
    const stageCutoff = new Date(Date.now() - B2_STAGE_TTL_MS);

    const expiredStages = await cacheCol
      .find({
        b2_stage_key: { $exists: true, $ne: '' },
        b2_stage_at: { $lt: stageCutoff },
      })
      .toArray();

    for (const doc of expiredStages) {
      await deleteB2Object(doc.b2_stage_key);
      await cacheCol.updateOne({ id: doc.id }, { $unset: { b2_stage_key: '', b2_stage_at: '' } });
    }
  } catch (err) {
    console.warn('[B2] Prune error:', err.message);
  }
}

const b2PruneTimer = setInterval(pruneExpiredB2Objects, 6 * 60 * 60 * 1000);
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

async function evictOldestB2HeadTails(userId, bytesNeeded, b2Cfg = null) {
  const maxQuota = b2Cfg?.maxQuotaBytes || config.b2.maxQuotaBytes;
  const cacheCol = await col('file_metadata_cache');
  let used = await getUserB2UsedBytes(userId);
  if (used + bytesNeeded <= maxQuota) return used;

  const candidates = await cacheCol
    .find({ user_id: userId, b2_head_key: { $exists: true, $ne: '' } })
    .sort({ b2_last_accessed_at: 1, cached_at: 1 })
    .toArray();

  for (const doc of candidates) {
    if (used + bytesNeeded <= maxQuota) break;
    await deleteB2Object(doc.b2_head_key, b2Cfg?.overrideConfig || null);
    const freed = Number(doc.b2_head_size || 0);
    await cacheCol.updateOne(
      { id: doc.id },
      {
        $set: { storage_backend: 'agent' },
        $unset: {
          b2_head_key: '',
          b2_head_size: '',
          b2_head_chunks: '',
          b2_tail_chunk_index: '',
          b2_is_preview: '',
          b2_is_partial_preview: '',
          b2_last_accessed_at: '',
        },
      }
    );
    used = Math.max(0, used - freed);
  }
  return used;
}

router.get('/b2/status', requireAuth, async (req, res) => {
  try {
    const b2Cfg = await getUserB2RuntimeConfig(req.session.userId);
    const usedBytes = b2Cfg.enabled ? await getUserB2UsedBytes(req.session.userId) : 0;
    return res.json({
      enabled: b2Cfg.enabled,
      videoCacheAllowed: b2Cfg.videoCacheAllowed,
      usedBytes,
      quotaBytes: b2Cfg.maxQuotaBytes,
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to read B2 status' });
  }
});

router.post('/b2/upload-init', requireAuth, async (req, res) => {
  try {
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
    const usedBytes = await evictOldestB2HeadTails(req.session.userId, incoming, b2Cfg);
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

// Hybrid Head+Tail cache init (stores only first ~4 chunks + last chunk in B2; full video stays on Agent)
router.post('/b2/headtail-init', requireAuth, async (req, res) => {
  try {
    const b2Cfg = await getUserB2RuntimeConfig(req.session.userId);
    if (!b2Cfg.enabled) {
      return res.status(503).json({ error: 'Backblaze B2 is disabled or not configured', code: 'B2_NOT_CONFIGURED' });
    }
    const { deviceId, volumeKey = 'internal', fileId, headTailSize = 0 } = req.body || {};
    if (!deviceId || !fileId) {
      return res.status(400).json({ error: 'deviceId and fileId are required' });
    }
    const devicesCol = await col('devices');
    const own = await devicesCol.findOne({ id: String(deviceId), user_id: req.session.userId });
    if (!own) return res.status(404).json({ error: 'Device not found' });

    await pruneExpiredB2Objects();
    const cleanFileId = String(fileId).replace(/[^A-Za-z0-9_-]/g, '');
    const cacheCol = await col('file_metadata_cache');
    const existing =
      (await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${cleanFileId}` })) ||
      (await cacheCol.findOne({ device_id: String(deviceId), entry_id: cleanFileId }));
    if (existing?.b2_head_key) {
      return res.status(200).json({
        alreadyExists: true,
        fileId: cleanFileId,
        headKey: existing.b2_head_key,
        uploadUrl: '',
      });
    }

    const incoming = Math.max(0, Number(headTailSize) || 0);
    const used = await evictOldestB2HeadTails(req.session.userId, incoming, b2Cfg);
    if (used + incoming > b2Cfg.maxQuotaBytes) {
      return res.status(507).json({
        error: 'B2 Head+Tail cache quota reached',
        code: 'STORAGE_QUOTA_EXCEEDED',
      });
    }

    const headKey = `${req.session.userId}/${deviceId}/${cleanFileId}.ht.clde2`;
    const uploadUrl = presignB2Url({
      method: 'PUT',
      objectKey: headKey,
      expiresSec: 900,
      overrideConfig: b2Cfg.overrideConfig,
    });
    return res.status(201).json({ alreadyExists: false, fileId: cleanFileId, headKey, uploadUrl });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Head+Tail init failed' });
  }
});

router.post('/b2/headtail-complete', requireAuth, async (req, res) => {
  try {
    const {
      deviceId,
      volumeKey = 'internal',
      fileId,
      headKey,
      headSize = 0,
      headChunkCount = 0,
      tailChunkIndex = -1,
      isPreview = false,
      isPartialPreview = false,
    } = req.body || {};
    if (!deviceId || !fileId || !headKey) {
      return res.status(400).json({ error: 'deviceId, fileId, and headKey are required' });
    }
    const cacheCol = await col('file_metadata_cache');
    const existing =
      (await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}` })) ||
      (await cacheCol.findOne({ device_id: String(deviceId), entry_id: String(fileId) }));
    if (!existing) {
      return res.status(404).json({ error: 'File metadata not found' });
    }
    await cacheCol.updateOne(
      { id: existing.id },
      {
        $set: {
          b2_head_key: String(headKey),
          b2_head_size: Number(headSize || 0),
          b2_head_chunks: Number(headChunkCount || 0),
          b2_tail_chunk_index: Number(tailChunkIndex),
          b2_is_preview: Boolean(isPreview),
          b2_is_partial_preview: Boolean(isPartialPreview),
          b2_last_accessed_at: new Date(),
          storage_backend: 'hybrid',
        },
      }
    );
    return res.json({ ok: true });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Head+Tail complete failed' });
  }
});

// Stream plan: returns B2 Head+Tail URL for instant start and triggers Agent -> B2 staging for middle chunks
router.get('/b2/stream-plan', requireAuth, async (req, res) => {
  try {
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
      (await cacheCol.findOne({ device_id: deviceId, entry_id: fileId })) ||
      (await cacheCol.findOne({ user_id: req.session.userId, entry_id: fileId }));
    if (!cached) {
      return res.status(404).json({ error: 'File not found' });
    }

    const chunkPlain = Number(cached.chunk_size || 1048576);
    const cipherChunkSize = chunkPlain + 40;
    const plainSize = Number(cached.plain_size || cached.size || 0);
    const totalChunks = plainSize <= 0 ? 1 : Math.ceil(plainSize / chunkPlain);

    const headKey = cached.b2_head_key || '';
    const isPreviewCached = Boolean(cached.b2_is_preview && headKey);
    const isPartialPreview = Boolean(isPreviewCached && cached.b2_is_partial_preview);
    const forceAgentOriginal = quality === 'original' || mode === 'continue';
    const usePreviewOnly = !forceAgentOriginal && isPreviewCached;
    const headChunkCount = headKey ? Number(cached.b2_head_chunks || 0) : 0;
    const tailChunkIndex = headKey ? Number(cached.b2_tail_chunk_index ?? -1) : -1;
    const headTailUrl = (!forceAgentOriginal || !isPreviewCached) && headKey
      ? presignB2Url({ method: 'GET', objectKey: headKey, expiresSec: 3600, overrideConfig: b2Cfg.overrideConfig })
      : '';
    if (headKey) {
      await cacheCol.updateOne({ id: cached.id }, { $set: { b2_last_accessed_at: new Date() } });
    }

    // If quality=standard (and not mode=continue) and a 360p preview is in B2, play from B2 without waking Agent.
    // If quality=original or mode=continue (watching past 1-min preview), fetch full original from Agent (skipping 360p preview headKey).
    const hasTail = tailChunkIndex >= 0 && tailChunkIndex === totalChunks - 1;
    const startChunk = usePreviewOnly
      ? totalChunks
      : (forceAgentOriginal && isPreviewCached) || !headKey
      ? 0
      : headChunkCount;
    const endChunk = !usePreviewOnly && !isPreviewCached && headKey && hasTail ? totalChunks - 2 : totalChunks - 1;

    let stageUrl = '';
    let stageStartChunk = -1;
    let stageEndChunk = -1;
    let stageStatus = 'not_needed';

    if (cached.storage_backend === 'b2' && cached.b2_object_key) {
      // Legacy full-B2 file
      stageUrl = presignB2Url({ method: 'GET', objectKey: cached.b2_object_key, expiresSec: 3600, overrideConfig: b2Cfg.overrideConfig });
      stageStatus = 'ready';
    } else if (startChunk <= endChunk) {
      stageStartChunk = startChunk;
      stageEndChunk = endChunk;
      const stageKey = `${req.session.userId}/${deviceId}/${cached.entry_id}.st.clde2`;
      stageUrl = presignB2Url({ method: 'GET', objectKey: stageKey, expiresSec: 3600, overrideConfig: b2Cfg.overrideConfig });
      const stagePutUrl = presignB2Url({ method: 'PUT', objectKey: stageKey, expiresSec: 900, overrideConfig: b2Cfg.overrideConfig });

      const presence = getDevicePresence(deviceId);
      const recentlyStaged =
        cached.b2_stage_key === stageKey &&
        cached.b2_stage_at &&
        Date.now() - new Date(cached.b2_stage_at).getTime() < 5 * 60 * 1000;
      if (!presence.connected && !recentlyStaged) {
        const jobsCol = await col('delivery_jobs');
        const stagedJob = await jobsCol.findOne({
          user_id: req.session.userId,
          dest_device_id: deviceId,
          file_id: cached.entry_id,
          status: { $in: ['STAGED', 'WAITING_FOR_AGENT', 'AGENT_CONNECTED', 'DELIVERING', 'FAILED_RETRYABLE'] },
        });
        const stagedProvider = stagedJob?.provider
          ? await getEnabledProviderForUser(req.session.userId, stagedJob.provider)
          : null;
        if (stagedJob?.object_key && stagedProvider?.isConfigured()) {
          stageUrl = await stagedProvider.presignDownload({ objectKey: stagedJob.object_key, expiresSec: 3600 });
          stageStartChunk = 0;
          stageEndChunk = totalChunks - 1;
          stageStatus = 'ready';
        } else {
          stageStatus = 'agent_offline';
        }
      } else {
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
            { $set: { b2_stage_key: stageKey, b2_stage_at: new Date() } }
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
      }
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
      totalChunks: usePreviewOnly ? headChunkCount : totalChunks,
      isPreview: usePreviewOnly,
      isPartialPreview,
      headTailUrl,
      headChunkCount,
      tailChunkIndex,
      stageUrl,
      stageStartChunk,
      stageEndChunk,
      stageStatus,
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to build stream plan' });
  }
});

router.post('/b2/stage-done', requireAuth, async (req, res) => {
  try {
    const { deviceId, volumeKey = 'internal', fileId } = req.body || {};
    if (!deviceId || !fileId) {
      return res.status(400).json({ error: 'deviceId and fileId are required' });
    }
    const cacheCol = await col('file_metadata_cache');
    const cached =
      (await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}` })) ||
      (await cacheCol.findOne({ device_id: String(deviceId), entry_id: String(fileId) }));
    if (cached?.b2_stage_key) {
      await deleteB2Object(cached.b2_stage_key);
      await cacheCol.updateOne({ id: cached.id }, { $unset: { b2_stage_key: '' } });
    }
    return res.json({ ok: true });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to clean stage object' });
  }
});

/**
 * 4-Tier Instant Source Waterfall (Zero Render File Bytes):
 *   1. Direct Google Drive (`gdrive_direct`) when cached or pinned
 *   2. Direct S3 cache (`s3_direct`) if stored in Filebase/B2
 *   3. Direct Device P2P (`agent_online`: WebRTC STUN / Tailscale) when NOT in Drive
 *   4. On-Demand Agent -> Google Drive Push (`on-demand-stage`) when P2P is blocked by CGNAT
 */
router.post('/resolve-source', requireAuth, async (req, res) => {
  try {
    const { deviceId, volumeKey = 'internal', fileId, queueIfOffline = false } = req.body || {};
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
      frameSize: Number(cached.frame_size || 0),
      integrityHash: cached.integrity_hash || '',
      streamHeader: cached.stream_header || '',
      encryptedMeta: cached.encrypted_meta || '',
      size: Number(cached.size || 0),
      plainSize: Number(cached.plain_size || cached.size || 0),
      pinnedImportant: Boolean(cached.pinned_important),
    };

    // Tier 1: Directly in Google Drive Pool (Important or LRU-cached)
    if (cached.drive_account_id && cached.drive_file_id) {
      const drivesCol = await col('google_drive_accounts');
      const acc = await drivesCol.findOne({ id: cached.drive_account_id, user_id: req.session.userId });
      if (acc && acc.enabled !== false) {
        const ticket = await mintDriveDownloadTicket(acc, cached.drive_file_id);
        await cacheCol.updateOne(
          { id: cached.id },
          { $set: { drive_last_accessed_at: new Date() } }
        ).catch(() => {});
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
    if (cacheS3ProvName && cacheS3Key) {
      const s3Prov = await getEnabledProviderForUser(req.session.userId, cacheS3ProvName);
      if (s3Prov) {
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
        return res.json({
          ...baseEnvelope,
          mode: 's3_direct',
          provider: cacheS3ProvName,
          downloadUrl,
        });
      }
    }

    // Optional instant video head+tail ticket in Drive while Agent prepares full stream
    let headTicket = null;
    if (cached.drive_account_id && cached.drive_head_id) {
      const drivesCol = await col('google_drive_accounts');
      const acc = await drivesCol.findOne({ id: cached.drive_account_id, user_id: req.session.userId });
      if (acc && acc.enabled !== false) {
        headTicket = await mintDriveDownloadTicket(acc, cached.drive_head_id).catch(() => null);
      }
    }

    // Tier 2: File was evicted from Drive / only on Agent Phone -> Check Online Agent P2P & On-Demand Drive
    const online = isDeviceConnected(String(deviceId));
    if (online) {
      const endpoints = getDeviceDirectEndpoints(String(deviceId));
      const pool = await getUserDrivePoolStats(req.session.userId);
      const canStageToDrive = pool.accounts.some((a) => a.enabled && a.status !== 'reauth_required');
      return res.json({
        ...baseEnvelope,
        mode: 'agent_online',
        tailscaleIp: endpoints.tailscaleIp,
        directUrl: endpoints.directUrl,
        webrtcCapable: true,
        canStageToDrive,
        headTicket,
        fallbackDownloadUrl: `/api/transfers/download?deviceId=${encodeURIComponent(String(deviceId))}&volumeKey=${encodeURIComponent(cached.volume_key || volumeKey)}&fileId=${encodeURIComponent(cached.entry_id)}`,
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
    } = req.body || {};
    if (!deviceId || !fileId) {
      return res.status(400).json({ error: 'deviceId and fileId are required' });
    }
    if (!isDeviceConnected(String(deviceId))) {
      return res.status(503).json({ error: 'Agent phone is offline' });
    }
    const cacheCol = await col('file_metadata_cache');
    const cached =
      (await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}` })) ||
      (await cacheCol.findOne({ user_id: req.session.userId, device_id: String(deviceId), entry_id: String(fileId) }));
    if (!cached) return res.status(404).json({ error: 'File metadata not found' });

    const totalSize = Number(cached.size || 0);
    const segmentSize = Number(length || 0);
    const neededBytes = segmentSize > 0 ? segmentSize : totalSize;

    // Try fitting whole file first (honors 'important' role if file is pinned Important or requested as important)
    const effectivePurpose = purpose === 'important' || cached.pinned_important ? 'important' : 'cache';
    let pick = await pickDriveAccountForWrite(req.session.userId, neededBytes, {
      purpose: effectivePurpose,
      allowScratchZone: true,
    });

    // Sliding-Window Fallback for 1 Google Account: if whole file > free + scratch space, allocate 64 MiB window
    let isSegmentedWindow = false;
    let effectiveLength = segmentSize;
    if (!pick.ok && segmentSize === 0 && totalSize > 64 * 1024 * 1024) {
      const windowBytes = 64 * 1024 * 1024;
      pick = await pickDriveAccountForWrite(req.session.userId, windowBytes, {
        purpose: 'scratch',
        allowScratchZone: true,
      });
      if (pick.ok) {
        isSegmentedWindow = true;
        effectiveLength = windowBytes;
      }
    }

    if (!pick.ok) {
      return res.status(507).json({ error: pick.reason });
    }

    const reqId = crypto.randomUUID();
    const targetName = isSegmentedWindow
      ? `${cached.entry_id}_seg_${Number(offset)}.part`
      : `${cached.entry_id}.clde3`;
    const session = await initiateDriveResumableUpload({
      accountDoc: pick.account._doc,
      fileName: targetName,
      sizeBytes: effectiveLength > 0 ? effectiveLength : totalSize,
      origin: String(req.headers.origin || ''),
    });

    const sent = sendDeviceNotification(String(deviceId), {
      type: MSG.STAGE_TO_DRIVE_ON_DEMAND,
      requestId: reqId,
      volumeKey: cached.volume_key || volumeKey,
      fileId: cached.entry_id,
      relativePath: cached.relative_path || `.cloudora-vault/${cached.entry_id}.clde3`,
      driveAccountId: session.accountId,
      sessionUri: session.sessionUri,
      accessToken: session.accessToken,
      offset: Number(offset || 0),
      length: effectiveLength,
      isSegmentedWindow,
    });
    if (!sent) return res.status(503).json({ error: 'Failed to contact Agent socket' });

    return res.status(202).json({
      ok: true,
      requestId: reqId,
      driveAccountId: session.accountId,
      isSegmentedWindow,
      offset: Number(offset || 0),
      length: effectiveLength,
      totalSize,
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to trigger on-demand Drive push' });
  }
});

// Called by Agent after direct resumable upload to Google Drive finishes for on-demand/pin pull
router.post('/on-demand-complete', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const {
      deviceId,
      volumeKey = 'internal',
      fileId,
      requestId = '',
      driveAccountId,
      driveFileId,
      size = 0,
      isSegmentedWindow = false,
      offset = 0,
    } = req.body || {};

    if (!deviceId || !fileId || !driveAccountId || !driveFileId) {
      return res.status(400).json({ error: 'deviceId, fileId, driveAccountId, and driveFileId are required' });
    }
    const drivesCol = await col('google_drive_accounts');
    const acc = await drivesCol.findOne({ id: String(driveAccountId), user_id: req.authUserId });
    if (!acc) return res.status(404).json({ error: 'Google Drive account not found' });

    const ticket = await mintDriveDownloadTicket(acc, driveFileId);

    if (!isSegmentedWindow) {
      const cacheCol = await col('file_metadata_cache');
      await cacheCol.updateOne(
        { id: `${deviceId}:${volumeKey}:${fileId}` },
        {
          $set: {
            drive_account_id: String(driveAccountId),
            drive_file_id: String(driveFileId),
            drive_size: Number(size || 0),
            drive_last_accessed_at: new Date(),
            pin_pending_stage: false,
            fetch_when_online: false,
            storage_backend: 'hybrid',
          },
        }
      );
    }

    broadcastToUser(req.authUserId, {
      type: MSG.STAGE_TO_DRIVE_READY,
      requestId,
      deviceId: String(deviceId),
      volumeKey: String(volumeKey),
      fileId: String(fileId),
      isSegmentedWindow: Boolean(isSegmentedWindow),
      offset: Number(offset || 0),
      driveAccountId: ticket.accountId,
      driveFileId: ticket.driveFileId,
      downloadUrl: ticket.downloadUrl,
      accessToken: ticket.accessToken,
    });

    return res.json({ ok: true, downloadUrl: ticket.downloadUrl, driveFileId: ticket.driveFileId });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to finalize on-demand Drive upload' });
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
