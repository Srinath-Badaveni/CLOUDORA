import crypto from 'crypto';
import { Router } from 'express';
import { config } from '../config.js';
import { col } from '../db/mongo.js';
import { requireAuth } from '../middleware/auth.js';
import { isB2Configured, presignB2Url } from '../services/b2Storage.js';
import { logAudit } from '../utils/audit.js';
import {
  encodeBinaryFrame,
  getActiveDownloadCount,
  getDeviceAgentPubKey,
  getDevicePresence,
  isDeviceConnected,
  registerDownloadStream,
  sendBinaryToDevice,
  sendDeviceRpc,
  unregisterDownloadStream,
} from '../ws/agentHub.js';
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
      encryptionVersion: 'e2ee-v1',
    });
  } catch (err) {
    await transfersCol.updateOne(
      { id: transferId },
      { $set: { status: 'failed', error_message: err.message, updated_at: new Date() } }
    );
    return res.status(err.status || 500).json({ error: err.message, transferId });
  }
});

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
            res.setHeader('X-Cloudora-E2EE', 'e2ee-v1');
            res.setHeader('X-Cloudora-File-Id', e2eeMeta.fileId || '');
            res.setHeader('X-Cloudora-Wrapped-Fek', e2eeMeta.wrappedFek || '');
            res.setHeader('X-Cloudora-Stream-Header', e2eeMeta.streamHeader || '');
            res.setHeader('X-Cloudora-Key-Version', String(e2eeMeta.keyVersion || 1));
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
      if (cached.encryption_version === 'e2ee-v1') {
        e2eeMeta = {
          fileId: cached.entry_id,
          wrappedFek: cached.wrapped_fek,
          streamHeader: cached.stream_header,
          keyVersion: cached.key_version || 1,
        };
      }
    } else if (!storagePath) {
      storagePath = `.cloudora-vault/${fileId}.clde`;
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
      streamHeader,
      encryptedMeta,
      keyVersion = 1,
      totalSize = 0,
      sha256 = null,
      transferId: requestedTransferId = null,
      resume = false,
    } = req.body || {};

    if (!deviceId || !['internal', 'microsd'].includes(volumeKey)) {
      return res.status(400).json({ error: 'Valid deviceId and volumeKey are required' });
    }
    if (encryptionVersion !== 'e2ee-v1' || !fileId || !wrappedFek || !streamHeader || !encryptedMeta) {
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

    const opaqueStorageName = `${fileId}.clde`;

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
        encryption_version: 'e2ee-v1',
        key_version: Number(keyVersion),
        wrapped_fek: String(wrappedFek),
        stream_header: String(streamHeader),
        encrypted_meta: String(encryptedMeta),
        total_size: Number(totalSize || 0),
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
    await cacheCol.updateOne(
      { id: `${tr.device_id}:${tr.volume_key}:${tr.file_id}` },
      {
        $set: {
          id: `${tr.device_id}:${tr.volume_key}:${tr.file_id}`,
          device_id: tr.device_id,
          volume_key: tr.volume_key,
          entry_id: tr.file_id,
          parent_id: tr.parent_id || 'root',
          relative_path: completeAck.relativePath,
          is_dir: false,
          size: Number(completeAck.size || tr.total_size),
          modified_at: now,
          encryption_version: 'e2ee-v1',
          key_version: tr.key_version || 1,
          wrapped_fek: tr.wrapped_fek,
          stream_header: tr.stream_header,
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
      encryptionVersion: 'e2ee-v1',
    });
  } catch (err) {
    await transfersCol.updateOne(
      { id: transferId },
      { $set: { status: 'failed', error_message: err.message, updated_at: new Date() } }
    );
    return res.status(err.status || 500).json({ error: err.message });
  }
});

async function getUserB2UsedBytes(userId) {
  const cacheCol = await col('file_metadata_cache');
  const rows = await cacheCol.find({ user_id: userId, storage_backend: 'b2' }).toArray();
  return rows.reduce((acc, r) => acc + Number(r.size || 0), 0);
}

router.get('/b2/status', requireAuth, async (req, res) => {
  try {
    const enabled = isB2Configured();
    const usedBytes = enabled ? await getUserB2UsedBytes(req.session.userId) : 0;
    return res.json({
      enabled,
      usedBytes,
      quotaBytes: config.b2.maxQuotaBytes,
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to read B2 status' });
  }
});

router.post('/b2/upload-init', requireAuth, async (req, res) => {
  try {
    if (!isB2Configured()) {
      return res.status(503).json({ error: 'Backblaze B2 is not configured', code: 'B2_NOT_CONFIGURED' });
    }
    const { deviceId, volumeKey = 'internal', fileId, totalSize = 0 } = req.body || {};
    if (!deviceId || !fileId) {
      return res.status(400).json({ error: 'deviceId and fileId are required' });
    }
    const devicesCol = await col('devices');
    const own = await devicesCol.findOne({ id: String(deviceId), user_id: req.session.userId });
    if (!own) return res.status(404).json({ error: 'Device not found' });
    if (own.status === 'revoked') return res.status(403).json({ error: 'Device revoked' });

    const usedBytes = await getUserB2UsedBytes(req.session.userId);
    const incoming = Math.max(0, Number(totalSize) || 0);
    if (usedBytes + incoming > config.b2.maxQuotaBytes) {
      return res.status(507).json({
        error: 'Cloud storage quota reached (9.5 GB free cap)',
        code: 'STORAGE_QUOTA_EXCEEDED',
        usedBytes,
        quotaBytes: config.b2.maxQuotaBytes,
      });
    }

    const cleanFileId = String(fileId).replace(/[^A-Za-z0-9_-]/g, '');
    const objectKey = `${req.session.userId}/${deviceId}/${cleanFileId}.clde2`;
    const uploadUrl = presignB2Url({ method: 'PUT', objectKey, expiresSec: 1800 });

    return res.status(201).json({
      fileId: cleanFileId,
      objectKey,
      uploadUrl,
      chunkSize: 1024 * 1024,
      usedBytes,
      quotaBytes: config.b2.maxQuotaBytes,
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
    if (!isB2Configured()) {
      return res.status(503).json({ error: 'Backblaze B2 is not configured', code: 'B2_NOT_CONFIGURED' });
    }
    const deviceId = String(req.query.deviceId || '');
    const volumeKey = String(req.query.volumeKey || 'internal');
    const fileId = String(req.query.fileId || '');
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
    });

    return res.json({
      downloadUrl,
      fileId: cached.entry_id,
      objectKey: cached.b2_object_key,
      encryptionVersion: cached.encryption_version || 'e2ee-v2',
      wrappedFek: cached.wrapped_fek,
      keyVersion: cached.key_version || 1,
      chunkSize: Number(cached.chunk_size || 1048576),
      size: Number(cached.size || 0),
      plainSize: Number(cached.plain_size || cached.size || 0),
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to generate download URL' });
  }
});

export default router;
