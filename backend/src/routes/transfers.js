import crypto from 'crypto';
import path from 'path';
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
const CHUNK_SIZE = 4 * 1024 * 1024;

const MIME_MAP = {
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.gif': 'image/gif',
  '.webp': 'image/webp',
  '.bmp': 'image/bmp',
  '.svg': 'image/svg+xml',
  '.avif': 'image/avif',
  '.heic': 'image/heic',
  '.mp4': 'video/mp4',
  '.webm': 'video/webm',
  '.mkv': 'video/x-matroska',
  '.mov': 'video/quicktime',
  '.avi': 'video/x-msvideo',
  '.3gp': 'video/3gpp',
  '.mp3': 'audio/mpeg',
  '.wav': 'audio/wav',
  '.ogg': 'audio/ogg',
  '.m4a': 'audio/mp4',
  '.flac': 'audio/flac',
  '.aac': 'audio/aac',
  '.pdf': 'application/pdf',
  '.txt': 'text/plain; charset=utf-8',
  '.log': 'text/plain; charset=utf-8',
  '.md': 'text/markdown; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.csv': 'text/csv; charset=utf-8',
  '.xml': 'application/xml; charset=utf-8',
  '.yaml': 'text/plain; charset=utf-8',
  '.yml': 'text/plain; charset=utf-8',
  '.html': 'text/html; charset=utf-8',
  '.htm': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.ts': 'text/plain; charset=utf-8',
  '.tsx': 'text/plain; charset=utf-8',
  '.jsx': 'text/plain; charset=utf-8',
  '.kt': 'text/plain; charset=utf-8',
  '.java': 'text/plain; charset=utf-8',
  '.py': 'text/plain; charset=utf-8',
  '.sh': 'text/plain; charset=utf-8',
  '.sql': 'text/plain; charset=utf-8',
  '.ini': 'text/plain; charset=utf-8',
  '.conf': 'text/plain; charset=utf-8',
  '.doc': 'application/msword',
  '.docx': 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
  '.xls': 'application/vnd.ms-excel',
  '.xlsx': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
  '.ppt': 'application/vnd.ms-powerpoint',
  '.pptx': 'application/vnd.openxmlformats-officedocument.presentationml.presentation',
  '.zip': 'application/zip',
  '.rar': 'application/vnd.rar',
  '.7z': 'application/x-7z-compressed',
  '.apk': 'application/vnd.android.package-archive',
};

function getMimeType(filename) {
  const ext = path.extname(filename).toLowerCase();
  return MIME_MAP[ext] || 'application/octet-stream';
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

router.post('/upload', requireAuth, async (req, res) => {
  const deviceId = String(req.query.deviceId || '');
  const volumeKey = String(req.query.volumeKey || 'internal');
  const targetDir = String(req.query.targetDir || '').replace(/^\/+/, '');
  const fileName = String(req.query.fileName || 'upload.bin');
  const totalSize = Number(req.headers['content-length'] || req.query.totalSize || 0);
  const expectedSha256 = req.query.sha256 ? String(req.query.sha256).toLowerCase() : null;

  if (!deviceId || !['internal', 'microsd'].includes(volumeKey)) {
    return res.status(400).json({ error: 'Valid deviceId and volumeKey are required' });
  }
  if (targetDir.includes('..') || targetDir.includes('\0')) {
    return res.status(400).json({ error: 'Invalid targetDir' });
  }

  const devicesCol = await col('devices');
  const own = await devicesCol.findOne({ id: deviceId, user_id: req.session.userId });
  if (!own) return res.status(404).json({ error: 'Device not found' });
  if (own.status === 'revoked') return res.status(403).json({ error: 'Device revoked' });
  if (!isDeviceConnected(deviceId)) return res.status(503).json({ error: 'Device is offline' });

  const transferId = crypto.randomUUID();
  const transfersCol = await col('transfers');
  await transfersCol.insertOne({
    id: transferId,
    user_id: req.session.userId,
    device_id: deviceId,
    volume_key: volumeKey,
    direction: 'upload',
    file_name: fileName,
    relative_path: targetDir,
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
      targetDir,
      fileName,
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

    await transfersCol.updateOne(
      { id: transferId },
      {
        $set: {
          status: 'completed',
          bytes_transferred: completeAck.size,
          sha256: completeAck.sha256,
          relative_path: completeAck.relativePath,
          file_name: completeAck.fileName,
          updated_at: new Date(),
        },
      }
    );

    await logAudit({
      userId: req.session.userId,
      deviceId,
      eventType: 'FILE_UPLOADED',
      ipAddress: req.ip,
      details: { volumeKey, path: completeAck.relativePath, size: completeAck.size, sha256: completeAck.sha256 },
    });

    return res.status(201).json({
      ok: true,
      transferId,
      fileName: completeAck.fileName,
      relativePath: completeAck.relativePath,
      size: completeAck.size,
      sha256: completeAck.sha256,
    });
  } catch (err) {
    await transfersCol.updateOne(
      { id: transferId },
      { $set: { status: 'failed', error_message: err.message, updated_at: new Date() } }
    );
    return res.status(err.status || 500).json({ error: err.message, transferId });
  }
});

export async function streamFileFromDevice({ res, userId, deviceId, volumeKey, relPath, preview = false, ip }) {
  if (!isDeviceConnected(deviceId)) {
    return res.status(503).json({ error: 'Device is offline' });
  }

  const transferId = crypto.randomUUID();
  const fileName = path.basename(relPath);
  const mime = getMimeType(fileName);
  const transfersCol = await col('transfers');

  await transfersCol.insertOne({
    id: transferId,
    user_id: userId,
    device_id: deviceId,
    volume_key: volumeKey,
    direction: 'download',
    file_name: fileName,
    relative_path: relPath,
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

  return new Promise((resolve) => {
    const cleanup = () => unregisterDownloadStream(transferId);

    registerDownloadStream(transferId, deviceId, {
      onChunk: (header, payload) => {
        if (!headersSent) {
          headersSent = true;
          res.setHeader('Content-Type', mime);
          if (header.totalSize) {
            res.setHeader('Content-Length', String(header.totalSize));
          }
          const disposition = preview ? 'inline' : 'attachment';
          res.setHeader('Content-Disposition', `${disposition}; filename="${encodeURIComponent(fileName)}"`);
          res.setHeader('X-Content-Type-Options', 'nosniff');
        }
        bytesSent += payload.length;
        res.write(payload);
      },
      onComplete: async (msg) => {
        cleanup();
        if (!headersSent) {
          res.setHeader('Content-Type', mime);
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
          eventType: 'FILE_DOWNLOADED',
          ipAddress: ip,
          details: { volumeKey, path: relPath, size: finalBytes },
        });
        resolve();
      },
      onError: async (err) => {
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

    res.on('close', cleanup);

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
  const relPath = String(req.query.path || '').replace(/^\/+/, '');
  const preview = req.query.preview === '1' || req.query.preview === 'true';

  if (!deviceId || !relPath || !['internal', 'microsd'].includes(volumeKey)) {
    return res.status(400).json({ error: 'deviceId, volumeKey, and path are required' });
  }
  if (relPath.includes('..') || relPath.includes('\0')) {
    return res.status(400).json({ error: 'Invalid path' });
  }

  const devicesCol = await col('devices');
  const own = await devicesCol.findOne({ id: deviceId, user_id: req.session.userId });
  if (!own) return res.status(404).json({ error: 'Device not found' });
  if (own.status === 'revoked') return res.status(403).json({ error: 'Device revoked' });

  return streamFileFromDevice({
    res,
    userId: req.session.userId,
    deviceId,
    volumeKey,
    relPath,
    preview,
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

// Resumable chunked upload endpoints for large files (Browser -> 4MB HTTP chunks -> Render -> WS -> Redmi)
router.post('/upload/init', requireAuth, async (req, res) => {
  try {
    const {
      deviceId,
      volumeKey = 'internal',
      targetDir = '',
      fileName = 'upload.bin',
      totalSize = 0,
      sha256 = null,
      transferId: requestedTransferId = null,
      resume = false,
    } = req.body || {};
    if (!deviceId || !['internal', 'microsd'].includes(volumeKey)) {
      return res.status(400).json({ error: 'Valid deviceId and volumeKey are required' });
    }
    const cleanDir = String(targetDir).replace(/^\/+/, '');
    if (cleanDir.includes('..') || cleanDir.includes('\0')) {
      return res.status(400).json({ error: 'Invalid targetDir' });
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

    if (!transferId) {
      transferId = crypto.randomUUID();
      await transfersCol.insertOne({
        id: transferId,
        user_id: req.session.userId,
        device_id: deviceId,
        volume_key: volumeKey,
        direction: 'upload',
        file_name: String(fileName),
        relative_path: cleanDir,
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
      targetDir: cleanDir,
      fileName: String(fileName),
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

    await transfersCol.updateOne(
      { id: transferId },
      {
        $set: {
          status: 'completed',
          bytes_transferred: completeAck.size,
          sha256: completeAck.sha256,
          relative_path: completeAck.relativePath,
          file_name: completeAck.fileName,
          updated_at: new Date(),
        },
      }
    );

    await logAudit({
      userId: req.session.userId,
      deviceId: tr.device_id,
      eventType: 'FILE_UPLOADED',
      ipAddress: req.ip,
      details: { volumeKey: tr.volume_key, path: completeAck.relativePath, size: completeAck.size, sha256: completeAck.sha256 },
    });

    return res.status(201).json({
      ok: true,
      transferId,
      fileName: completeAck.fileName,
      relativePath: completeAck.relativePath,
      size: completeAck.size,
      sha256: completeAck.sha256,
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
