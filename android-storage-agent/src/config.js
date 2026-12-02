import dotenv from 'dotenv';
import fs from 'fs';
import os from 'os';
import path from 'path';
import { fileURLToPath } from 'url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
export const AGENT_ROOT = path.resolve(__dirname, '..');

dotenv.config({ path: path.join(AGENT_ROOT, '.env') });

export const CREDENTIALS_PATH = path.join(AGENT_ROOT, 'device-credentials.json');
export const PID_FILE_PATH = path.join(AGENT_ROOT, '.agent.pid');

export function loadCredentials() {
  if (!fs.existsSync(CREDENTIALS_PATH)) {
    return null;
  }
  const raw = fs.readFileSync(CREDENTIALS_PATH, 'utf8');
  return JSON.parse(raw);
}

export function getDefaultInternalPath() {
  if (process.env.INTERNAL_STORAGE_PATH) {
    return path.resolve(process.env.INTERNAL_STORAGE_PATH);
  }
  const termuxShared = path.join(os.homedir(), 'storage', 'shared');
  if (fs.existsSync(termuxShared)) {
    return path.join(termuxShared, 'PocketCloud');
  }
  return path.join('/storage/emulated/0', 'PocketCloud');
}

export function getConfig() {
  const creds = loadCredentials();
  const serverUrl = (process.env.SERVER_URL || creds?.serverUrl || 'http://localhost:3000').replace(/\/+$/, '');
  const wsUrl = serverUrl.replace(/^http:/i, 'ws:').replace(/^https:/i, 'wss:') + '/ws/agent';

  return {
    agentVersion: '1.0.0',
    serverUrl,
    wsUrl,
    deviceId: process.env.DEVICE_ID || creds?.deviceId || '',
    deviceToken: process.env.DEVICE_TOKEN || creds?.deviceToken || '',
    deviceName: process.env.DEVICE_NAME || creds?.deviceName || 'Redmi 9 Power',
    internalStoragePath: getDefaultInternalPath(),
    microSdStoragePath: process.env.MICROSD_STORAGE_PATH ? path.resolve(process.env.MICROSD_STORAGE_PATH) : '',
    safHelperUrl: process.env.SAF_HELPER_URL || '',
    heartbeatIntervalMs: parseInt(process.env.HEARTBEAT_INTERVAL_MS || '30000', 10),
    storagePollIntervalMs: parseInt(process.env.STORAGE_POLL_INTERVAL_MS || '60000', 10),
    chunkSizeBytes: parseInt(process.env.CHUNK_SIZE_BYTES || String(4 * 1024 * 1024), 10),
    maxConcurrentTransfers: parseInt(process.env.MAX_CONCURRENT_TRANSFERS || '3', 10),
  };
}
