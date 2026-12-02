import { execFile } from 'child_process';
import crypto from 'crypto';
import fs from 'fs';
import os from 'os';
import WebSocket from 'ws';
import { getConfig, PID_FILE_PATH } from './config.js';
import { InternalStorageAdapter } from './adapters/internalStorage.js';
import { MicroSdStorageAdapter } from './adapters/microSdStorage.js';
import { TransferManager } from './transferManager.js';
import { decodeBinaryFrame } from './utils/pathSecurity.js';

function acquirePidLock() {
  if (fs.existsSync(PID_FILE_PATH)) {
    const raw = fs.readFileSync(PID_FILE_PATH, 'utf8').trim();
    const oldPid = parseInt(raw, 10);
    if (Number.isFinite(oldPid) && oldPid !== process.pid) {
      try {
        process.kill(oldPid, 0);
        console.error(`[Agent] Another instance is already running (PID ${oldPid}). Exiting.`);
        process.exit(1);
      } catch {
        // Stale PID file; safe to overwrite
      }
    }
  }
  fs.writeFileSync(PID_FILE_PATH, String(process.pid), 'utf8');
}

function releasePidLock() {
  try {
    if (fs.existsSync(PID_FILE_PATH)) {
      const raw = fs.readFileSync(PID_FILE_PATH, 'utf8').trim();
      if (parseInt(raw, 10) === process.pid) {
        fs.unlinkSync(PID_FILE_PATH);
      }
    }
  } catch {
    // ignore
  }
}

function getBatteryTelemetry() {
  return new Promise((resolve) => {
    execFile('termux-battery-status', [], { timeout: 2000 }, (err, stdout) => {
      if (err || !stdout) return resolve(null);
      try {
        const b = JSON.parse(stdout);
        resolve({
          percentage: b.percentage ?? null,
          temperature: b.temperature ?? null,
          status: b.status ?? null,
          health: b.health ?? null,
        });
      } catch {
        resolve(null);
      }
    });
  });
}

async function collectVolumes(internalAdapter, microSdAdapter) {
  const internalStatus = internalAdapter.getStatus();
  const microSdStatus = await microSdAdapter.getStatusAsync();
  return [internalStatus, microSdStatus];
}

export async function startAgent() {
  const cfg = getConfig();
  if (!cfg.deviceId || !cfg.deviceToken) {
    console.error('[Agent] Device is not paired. Run: npm run pair -- --server <URL> --code <CODE>');
    process.exit(1);
  }

  acquirePidLock();

  const internalAdapter = new InternalStorageAdapter(cfg.internalStoragePath);
  const microSdAdapter = new MicroSdStorageAdapter({
    configuredPath: cfg.microSdStoragePath,
    safHelperUrl: cfg.safHelperUrl,
  });
  const adapters = {
    internal: internalAdapter,
    microsd: microSdAdapter,
  };

  const transferManager = new TransferManager({
    adapters,
    maxConcurrent: cfg.maxConcurrentTransfers,
    chunkSizeBytes: cfg.chunkSizeBytes,
  });

  let ws = null;
  let heartbeatTimer = null;
  let storagePollTimer = null;
  let reconnectTimer = null;
  let reconnectAttempt = 0;
  let shuttingDown = false;

  const stopTimers = () => {
    if (heartbeatTimer) clearInterval(heartbeatTimer);
    if (storagePollTimer) clearInterval(storagePollTimer);
    heartbeatTimer = null;
    storagePollTimer = null;
  };

  const sendJson = (obj) => {
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify({ protocolVersion: '1.0', ...obj }));
    }
  };

  const scheduleReconnect = () => {
    if (shuttingDown || reconnectTimer) return;
    const baseDelay = Math.min(60000, 1000 * Math.pow(2, reconnectAttempt));
    const jitter = Math.floor(Math.random() * 1000);
    const delay = baseDelay + jitter;
    reconnectAttempt = Math.min(reconnectAttempt + 1, 6);
    console.log(`[Agent] Reconnecting in ${Math.round(delay / 1000)}s...`);
    reconnectTimer = setTimeout(() => {
      reconnectTimer = null;
      connect();
    }, delay);
  };

  const handleControlMessage = async (msg) => {
    const { type, requestId } = msg;

    if (type === 'DEVICE_REGISTER_ACK') {
      if (msg.status === 'ok') {
        reconnectAttempt = 0;
        console.log(`[Agent] Authenticated as ${msg.deviceName} (${msg.deviceId})`);
        const volumes = await collectVolumes(internalAdapter, microSdAdapter);
        sendJson({
          type: 'STORAGE_STATUS',
          requestId: crypto.randomUUID(),
          deviceId: cfg.deviceId,
          volumes,
          timestamp: new Date().toISOString(),
        });
      } else {
        console.error(`[Agent] Registration rejected: ${msg.error}`);
      }
      return;
    }

    if (type === 'HEARTBEAT_ACK') {
      return;
    }

    if (type === 'GET_STORAGE_STATUS') {
      const volumes = await collectVolumes(internalAdapter, microSdAdapter);
      sendJson({
        type: 'STORAGE_STATUS',
        requestId: requestId || crypto.randomUUID(),
        deviceId: cfg.deviceId,
        volumes,
        timestamp: new Date().toISOString(),
      });
      return;
    }

    if (type === 'LIST_FILES') {
      try {
        const adapter = adapters[msg.volumeKey];
        if (!adapter) throw new Error(`Unknown volume: ${msg.volumeKey}`);
        const result = adapter.listFiles(msg.path || '', {
          search: msg.search,
          sortBy: msg.sortBy,
          sortOrder: msg.sortOrder,
          page: msg.page,
          pageSize: msg.pageSize,
        });
        sendJson({
          type: 'FILE_LIST_RESULT',
          requestId,
          deviceId: cfg.deviceId,
          status: 'ok',
          ...result,
          volumeStatus: adapter.getStatus().status,
          timestamp: new Date().toISOString(),
        });
      } catch (err) {
        sendJson({
          type: 'FILE_LIST_RESULT',
          requestId,
          deviceId: cfg.deviceId,
          status: 'error',
          volumeKey: msg.volumeKey,
          path: msg.path || '',
          error: err.message,
          errorCode: err.code || 'LIST_ERROR',
          timestamp: new Date().toISOString(),
        });
      }
      return;
    }

    if (type === 'CREATE_FOLDER') {
      try {
        const adapter = adapters[msg.volumeKey];
        if (!adapter) throw new Error(`Unknown volume: ${msg.volumeKey}`);
        const created = adapter.createFolder(msg.parentPath || '', msg.name);
        sendJson({
          type: 'CREATE_FOLDER_RESULT',
          requestId,
          deviceId: cfg.deviceId,
          status: 'ok',
          ...created,
        });
      } catch (err) {
        sendJson({
          type: 'CREATE_FOLDER_RESULT',
          requestId,
          deviceId: cfg.deviceId,
          status: 'error',
          error: err.message,
        });
      }
      return;
    }

    if (type === 'RENAME_FILE') {
      try {
        const adapter = adapters[msg.volumeKey];
        if (!adapter) throw new Error(`Unknown volume: ${msg.volumeKey}`);
        const renamed = adapter.renameEntry(msg.path, msg.newName);
        sendJson({ type: 'RENAME_FILE_RESULT', requestId, deviceId: cfg.deviceId, status: 'ok', ...renamed });
      } catch (err) {
        sendJson({ type: 'RENAME_FILE_RESULT', requestId, deviceId: cfg.deviceId, status: 'error', error: err.message });
      }
      return;
    }

    if (type === 'MOVE_FILE') {
      try {
        const adapter = adapters[msg.volumeKey];
        if (!adapter) throw new Error(`Unknown volume: ${msg.volumeKey}`);
        const moved = adapter.moveEntry(msg.sourcePath, msg.targetDirPath || '');
        sendJson({ type: 'MOVE_FILE_RESULT', requestId, deviceId: cfg.deviceId, status: 'ok', ...moved });
      } catch (err) {
        sendJson({ type: 'MOVE_FILE_RESULT', requestId, deviceId: cfg.deviceId, status: 'error', error: err.message });
      }
      return;
    }

    if (type === 'DELETE_FILE') {
      try {
        const adapter = adapters[msg.volumeKey];
        if (!adapter) throw new Error(`Unknown volume: ${msg.volumeKey}`);
        const deleted = adapter.deleteEntry(msg.path);
        sendJson({ type: 'DELETE_FILE_RESULT', requestId, deviceId: cfg.deviceId, status: 'ok', ...deleted });
      } catch (err) {
        sendJson({ type: 'DELETE_FILE_RESULT', requestId, deviceId: cfg.deviceId, status: 'error', error: err.message });
      }
      return;
    }

    if (type === 'UPLOAD_START') {
      try {
        const res = transferManager.startUpload(msg);
        sendJson({ type: 'UPLOAD_START_ACK', requestId, deviceId: cfg.deviceId, status: 'ok', ...res });
      } catch (err) {
        sendJson({ type: 'UPLOAD_START_ACK', requestId, deviceId: cfg.deviceId, status: 'error', transferId: msg.transferId, error: err.message });
      }
      return;
    }

    if (type === 'UPLOAD_COMPLETE') {
      try {
        const res = transferManager.completeUpload(msg.transferId);
        sendJson({ type: 'UPLOAD_COMPLETE', requestId, deviceId: cfg.deviceId, status: 'ok', ...res });
      } catch (err) {
        sendJson({ type: 'UPLOAD_COMPLETE', requestId, deviceId: cfg.deviceId, status: 'error', transferId: msg.transferId, error: err.message });
      }
      return;
    }

    if (type === 'TRANSFER_RESUME') {
      const offset = transferManager.getResumeOffset(msg.transferId, msg.volumeKey);
      sendJson({ type: 'TRANSFER_RESUME_RESULT', requestId, deviceId: cfg.deviceId, transferId: msg.transferId, offset });
      return;
    }

    if (type === 'TRANSFER_CANCEL') {
      const cancelled = transferManager.cancelTransfer(msg.transferId);
      sendJson({ type: 'TRANSFER_CANCEL_RESULT', requestId, deviceId: cfg.deviceId, transferId: msg.transferId, cancelled });
      return;
    }

    if (type === 'DOWNLOAD_REQUEST') {
      transferManager.streamDownload(
        {
          transferId: msg.transferId,
          requestId,
          deviceId: cfg.deviceId,
          volumeKey: msg.volumeKey,
          relPath: msg.path,
          offset: msg.offset || 0,
          chunkSize: msg.chunkSize,
        },
        ws
      ).catch((err) => {
        sendJson({
          type: 'DOWNLOAD_COMPLETE',
          requestId,
          transferId: msg.transferId,
          deviceId: cfg.deviceId,
          status: 'error',
          error: err.message,
        });
      });
    }
  };

  const connect = () => {
    if (shuttingDown) return;
    console.log(`[Agent] Connecting to ${cfg.wsUrl} ...`);
    ws = new WebSocket(cfg.wsUrl, { handshakeTimeout: 15000 });

    ws.on('open', async () => {
      console.log('[Agent] WebSocket connected. Sending DEVICE_REGISTER...');
      const volumes = await collectVolumes(internalAdapter, microSdAdapter);
      sendJson({
        type: 'DEVICE_REGISTER',
        requestId: crypto.randomUUID(),
        deviceId: cfg.deviceId,
        deviceToken: cfg.deviceToken,
        deviceName: cfg.deviceName,
        agentVersion: cfg.agentVersion,
        volumes,
        timestamp: new Date().toISOString(),
      });

      stopTimers();
      heartbeatTimer = setInterval(async () => {
        const battery = await getBatteryTelemetry();
        sendJson({
          type: 'HEARTBEAT',
          requestId: crypto.randomUUID(),
          deviceId: cfg.deviceId,
          uptimeSec: Math.floor(os.uptime()),
          battery,
          timestamp: new Date().toISOString(),
        });
      }, cfg.heartbeatIntervalMs);

      storagePollTimer = setInterval(async () => {
        const updatedVolumes = await collectVolumes(internalAdapter, microSdAdapter);
        sendJson({
          type: 'STORAGE_STATUS',
          requestId: crypto.randomUUID(),
          deviceId: cfg.deviceId,
          volumes: updatedVolumes,
          timestamp: new Date().toISOString(),
        });
      }, cfg.storagePollIntervalMs);
    });

    ws.on('message', async (raw, isBinary) => {
      if (isBinary) {
        try {
          const { header, payload } = decodeBinaryFrame(Buffer.isBuffer(raw) ? raw : Buffer.from(raw));
          if (header.type === 'UPLOAD_CHUNK') {
            transferManager.handleUploadChunk(header, payload, ws);
          }
        } catch (err) {
          sendJson({ type: 'ERROR', error: err.message });
        }
        return;
      }

      try {
        const msg = JSON.parse(raw.toString('utf8'));
        await handleControlMessage(msg);
      } catch (err) {
        console.error('[Agent] Message handling error:', err.message);
      }
    });

    ws.on('close', (code, reason) => {
      stopTimers();
      console.warn(`[Agent] Disconnected (code=${code}, reason=${reason?.toString() || 'none'})`);
      if (code === 4003) {
        console.error('[Agent] Authentication failed or device revoked. Stopping reconnect.');
        releasePidLock();
        process.exit(1);
      }
      scheduleReconnect();
    });

    ws.on('error', (err) => {
      console.error('[Agent] WebSocket error:', err.message);
    });
  };

  const shutdown = () => {
    shuttingDown = true;
    stopTimers();
    if (reconnectTimer) clearTimeout(reconnectTimer);
    if (ws) {
      try { ws.close(1000, 'Agent shutting down'); } catch { /* ignore */ }
    }
    releasePidLock();
    process.exit(0);
  };

  process.on('SIGINT', shutdown);
  process.on('SIGTERM', shutdown);
  process.on('exit', releasePidLock);

  connect();
}

// Allow importing without auto-starting in tests
const isMain = process.argv[1] && import.meta.url.endsWith(process.argv[1].replace(/\\/g, '/').split('/').pop());
if (isMain) {
  startAgent();
}
