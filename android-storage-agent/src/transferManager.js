import crypto from 'crypto';
import fs from 'fs';
import path from 'path';
import {
  encodeBinaryFrame,
  safeResolveInside,
  sanitizeName,
  uniqueDestination,
} from './utils/pathSecurity.js';

export class TransferManager {
  constructor({ adapters, maxConcurrent = 3, chunkSizeBytes = 4 * 1024 * 1024 }) {
    this.adapters = adapters;
    this.maxConcurrent = maxConcurrent;
    this.chunkSizeBytes = chunkSizeBytes;
    // Map<transferId, { volumeKey, tempPath, finalDirAbs, desiredName, totalSize, expectedSha256, bytesReceived, hash, fd, lastActivityMs }>
    this.activeUploads = new Map();
    // Set<transferId>
    this.cancelledTransfers = new Set();
  }

  getActiveCount() {
    return this.activeUploads.size;
  }

  startUpload({ transferId, volumeKey, targetDir = '', fileName, totalSize, expectedSha256 = null, offset = 0, resume = false }) {
    if (this.activeUploads.size >= this.maxConcurrent && !this.activeUploads.has(transferId)) {
      throw new Error(`Max concurrent transfers (${this.maxConcurrent}) reached`);
    }

    const adapter = this.adapters[volumeKey];
    if (!adapter) throw new Error(`Unknown volume: ${volumeKey}`);
    const root = adapter.resolveRoot();
    if (!root) throw new Error(`${adapter.label} is not mounted`);

    const status = adapter.getStatus();
    if (!status.writable) {
      throw new Error(`${adapter.label} is not writable (status: ${status.status})`);
    }

    const isVaultDir = targetDir === '.cloudora-vault';
    const { absPath: finalDirAbs } = safeResolveInside(root, targetDir, { mustExist: !isVaultDir });
    if (isVaultDir && !fs.existsSync(finalDirAbs)) {
      fs.mkdirSync(finalDirAbs, { recursive: true });
    }
    if (!fs.lstatSync(finalDirAbs).isDirectory()) {
      throw new Error('Target upload path is not a directory');
    }

    const tmpDir = adapter.getTempDir();
    const cleanFileName = sanitizeName(fileName, 'upload.bin');
    const tempPath = path.join(tmpDir, `${sanitizeName(transferId)}.part`);

    let currentBytes = 0;
    const hash = crypto.createHash('sha256');

    const effectiveOffset = offset > 0 ? offset : (resume ? this.getResumeOffset(transferId, volumeKey) : 0);
    if (effectiveOffset > 0 && fs.existsSync(tempPath)) {
      const existingSize = fs.statSync(tempPath).size;
      if (existingSize === effectiveOffset) {
        // Re-hash existing .part prefix so final SHA-256 matches full file
        const buf = Buffer.allocUnsafe(Math.min(1024 * 1024, existingSize || 1));
        const rfd = fs.openSync(tempPath, 'r');
        try {
          let pos = 0;
          while (pos < existingSize) {
            const read = fs.readSync(rfd, buf, 0, Math.min(buf.length, existingSize - pos), pos);
            if (read <= 0) break;
            hash.update(buf.subarray(0, read));
            pos += read;
          }
        } finally {
          fs.closeSync(rfd);
        }
        currentBytes = existingSize;
      }
    }

    const fd = fs.openSync(tempPath, currentBytes > 0 ? 'a' : 'w');
    this.cancelledTransfers.delete(transferId);

    this.activeUploads.set(transferId, {
      transferId,
      volumeKey,
      tempPath,
      finalDirAbs,
      desiredName: cleanFileName,
      totalSize: Number(totalSize || 0),
      expectedSha256,
      bytesReceived: currentBytes,
      hash,
      fd,
      lastActivityMs: Date.now(),
    });

    return { transferId, offset: currentBytes };
  }

  handleUploadChunk(header, payloadBuf, ws) {
    const { transferId, offset, chunkSha256 } = header;
    const state = this.activeUploads.get(transferId);
    if (!state) {
      throw new Error(`No active upload for transferId ${transferId}`);
    }

    if (chunkSha256) {
      const actualChunkHash = crypto.createHash('sha256').update(payloadBuf).digest('hex');
      if (actualChunkHash !== chunkSha256) {
        throw new Error(`Chunk SHA-256 mismatch at offset ${offset}`);
      }
    }

    if (typeof offset === 'number' && offset !== state.bytesReceived) {
      throw new Error(`Unexpected chunk offset ${offset}, expected ${state.bytesReceived}`);
    }

    fs.writeSync(state.fd, payloadBuf, 0, payloadBuf.length, null);
    state.hash.update(payloadBuf);
    state.bytesReceived += payloadBuf.length;
    state.lastActivityMs = Date.now();

    if (ws && ws.readyState === 1) {
      ws.send(
        JSON.stringify({
          protocolVersion: '1.0',
          type: 'UPLOAD_PROGRESS',
          transferId,
          bytesReceived: state.bytesReceived,
          totalSize: state.totalSize,
          status: 'transferring',
          timestamp: new Date().toISOString(),
        })
      );
    }
    return state.bytesReceived;
  }

  completeUpload(transferId) {
    const state = this.activeUploads.get(transferId);
    if (!state) {
      throw new Error(`No active upload for transferId ${transferId}`);
    }

    try {
      fs.fsyncSync(state.fd);
    } catch {
      // fsync may be unsupported on some Android FUSE mounts
    }
    fs.closeSync(state.fd);
    this.activeUploads.delete(transferId);

    const actualSha256 = state.hash.digest('hex');
    if (state.expectedSha256 && actualSha256 !== state.expectedSha256.toLowerCase()) {
      try { fs.unlinkSync(state.tempPath); } catch { /* ignore */ }
      throw new Error(`Full-file SHA-256 mismatch (expected ${state.expectedSha256}, got ${actualSha256})`);
    }

    const finalName = uniqueDestination(state.finalDirAbs, state.desiredName);
    const finalAbs = path.join(state.finalDirAbs, finalName);
    fs.renameSync(state.tempPath, finalAbs);

    const adapter = this.adapters[state.volumeKey];
    const rootReal = fs.realpathSync(adapter.resolveRoot());
    const relPath = path.relative(rootReal, finalAbs).replace(/\\/g, '/');

    return {
      transferId,
      volumeKey: state.volumeKey,
      fileName: finalName,
      relativePath: relPath,
      size: state.bytesReceived,
      sha256: actualSha256,
    };
  }

  getResumeOffset(transferId, volumeKey) {
    const active = this.activeUploads.get(transferId);
    if (active) return active.bytesReceived;
    const adapter = this.adapters[volumeKey];
    if (!adapter) return 0;
    try {
      const tmpPath = path.join(adapter.getTempDir(), `${sanitizeName(transferId)}.part`);
      if (fs.existsSync(tmpPath)) {
        return fs.statSync(tmpPath).size;
      }
    } catch {
      // ignore
    }
    return 0;
  }

  cancelTransfer(transferId) {
    this.cancelledTransfers.add(transferId);
    const state = this.activeUploads.get(transferId);
    if (state) {
      try { fs.closeSync(state.fd); } catch { /* ignore */ }
      try { fs.unlinkSync(state.tempPath); } catch { /* ignore */ }
      this.activeUploads.delete(transferId);
      return true;
    }
    return false;
  }

  async streamDownload({ transferId, requestId, deviceId, volumeKey, relPath, offset = 0, chunkSize }, ws) {
    const adapter = this.adapters[volumeKey];
    if (!adapter) throw new Error(`Unknown volume: ${volumeKey}`);
    const root = adapter.resolveRoot();
    if (!root) throw new Error(`${adapter.label} is not mounted`);

    const { absPath } = safeResolveInside(root, relPath, { mustExist: true });
    const stat = fs.lstatSync(absPath);
    if (stat.isDirectory()) {
      throw new Error('Cannot download a directory');
    }

    const effectiveChunk = Math.min(8 * 1024 * 1024, Math.max(64 * 1024, Number(chunkSize) || this.chunkSizeBytes));
    const totalSize = stat.size;
    const hash = crypto.createHash('sha256');
    let currentOffset = Math.max(0, Number(offset) || 0);
    let chunkIndex = 0;

    const stream = fs.createReadStream(absPath, {
      start: currentOffset,
      highWaterMark: effectiveChunk,
    });

    for await (const chunk of stream) {
      if (this.cancelledTransfers.has(transferId) || ws.readyState !== 1) {
        stream.destroy();
        return;
      }

      // Apply WebSocket backpressure so memory stays bounded
      while (ws.bufferedAmount > 16 * 1024 * 1024 && ws.readyState === 1) {
        await new Promise((r) => setTimeout(r, 25));
      }

      const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
      hash.update(buf);
      const chunkSha256 = crypto.createHash('sha256').update(buf).digest('hex');

      const frame = encodeBinaryFrame(
        {
          protocolVersion: '1.0',
          type: 'DOWNLOAD_CHUNK',
          requestId,
          transferId,
          deviceId,
          chunkIndex,
          offset: currentOffset,
          length: buf.length,
          totalSize,
          chunkSha256,
        },
        buf
      );

      ws.send(frame, { binary: true });
      currentOffset += buf.length;
      chunkIndex += 1;
    }

    if (ws.readyState === 1) {
      ws.send(
        JSON.stringify({
          protocolVersion: '1.0',
          type: 'DOWNLOAD_COMPLETE',
          requestId,
          transferId,
          deviceId,
          status: 'ok',
          totalSize,
          sha256: hash.digest('hex'),
          timestamp: new Date().toISOString(),
        })
      );
    }
  }
}
