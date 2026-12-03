import crypto from 'crypto';
import { Router } from 'express';
import { col } from '../db/mongo.js';
import { requireAuth } from '../middleware/auth.js';
import { logAudit } from '../utils/audit.js';
import {
  encodeBinaryFrame,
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
  if (!isDeviceConnected(deviceId)) {
    return res.status(503).json({ error: 'Device is offline' });
  }

  const transferId = crypto.randomUUID();
  const transfersCol = await col('transfers');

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
  let finished = false;

  return new Promise((resolve) => {
    const cleanup = () => unregisterDownloadStream(transferId);

    registerDownloadStream(transferId, deviceId, {
      onChunk: (header, payload) => {
        if (!headersSent) {
          headersSent = true;
          res.setHeader('Content-Type', 'application/octet-stream');
          res.setHeader('Cache-Control', 'no-store');
          res.setHeader('X-Accel-Buffering', 'no');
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
        bytesSent += payload.length;
        res.write(payload);
      },
      onComplete: async (msg) => {
        finished = true;
        cleanup();
        if (!headersSent) {
          res.setHeader('Content-Type', 'application/octet-stream');
          res.setHeader('Content-Length', '0');
        }
        res.end();
        const finalBytes = msg.totalSize || bytesSent;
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
        finished = true;
        cleanup();
        await transfersCol.updateOne(
          { id: transferId },
          { $set: { status: 'failed', error_message: err.message, updated_at: new Date() } }
        );
        if (!headersSent) {
          res.status(502).json({ error: err.message });
        } else {
          res.destroy(err);
        }
        resolve();
      },
    });

    res.on('close', () => {
      cleanup();
      if (!finished && isDeviceConnected(deviceId)) {
        sendDeviceRpc(deviceId, { type: MSG.TRANSFER_CANCEL, transferId }, 5000).catch(() => {});
      }
      resolve();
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
    ).catch(() => {});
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

export default router;
