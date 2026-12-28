import { apiFetch } from '../../../api/client';
import {
  DROP_DEFAULT_DAILY_LIMIT_BYTES,
  DropDeviceRecord,
  DropFileItem,
  DropSettingsState,
  DropTransferManifest,
} from '../models/dropTypes';
import { encryptDropFileToBlob, generateDropDeviceKeyPair, wrapDropTransferKey } from '../encryption/dropCrypto';
import {
  ensureDropDriveFolders,
  fetchApprovedDropDevicesWeb,
  getDropTokenState,
  reserveDropDailyQuotaWeb,
  uploadBlobResumableWeb,
  upsertDropJsonFile,
} from '../drive/dropDriveClient';

const SETTINGS_KEY = 'cloudora_drop_web_settings';
const HISTORY_KEY = 'cloudora_drop_web_history';
const DEVICE_KEY = 'cloudora_drop_web_device';

export function loadDropWebSettings(): DropSettingsState {
  try {
    const raw = localStorage.getItem(SETTINGS_KEY);
    if (raw) {
      return {
        enabled: true,
        oauthClientId: '',
        connectedEmail: '',
        destinationFolder: 'Pictures/Cloudora-Inbox',
        backupTarget: 'GOOGLE_DRIVE',
        autoCleanupAfterVerifiedBackup: false,
        dailyLimitBytes: DROP_DEFAULT_DAILY_LIMIT_BYTES,
        ...JSON.parse(raw),
      };
    }
  } catch {
    // ignore
  }
  return {
    enabled: true,
    oauthClientId: '',
    connectedEmail: '',
    destinationFolder: 'Pictures/Cloudora-Inbox',
    backupTarget: 'GOOGLE_DRIVE',
    autoCleanupAfterVerifiedBackup: false,
    dailyLimitBytes: DROP_DEFAULT_DAILY_LIMIT_BYTES,
  };
}

export function saveDropWebSettings(next: DropSettingsState): void {
  localStorage.setItem(SETTINGS_KEY, JSON.stringify(next));
}

export function loadDropWebHistory(): DropTransferManifest[] {
  try {
    const raw = localStorage.getItem(HISTORY_KEY);
    return raw ? (JSON.parse(raw) as DropTransferManifest[]) : [];
  } catch {
    return [];
  }
}

export function saveDropWebManifest(manifest: DropTransferManifest): DropTransferManifest[] {
  const list = loadDropWebHistory().filter((m) => m.transferId !== manifest.transferId);
  const next = [manifest, ...list].slice(0, 100);
  localStorage.setItem(HISTORY_KEY, JSON.stringify(next));
  return next;
}

export async function getOrCreateWebDropDevice(): Promise<{ deviceId: string; publicKeyB64: string }> {
  try {
    const raw = localStorage.getItem(DEVICE_KEY);
    if (raw) return JSON.parse(raw) as { deviceId: string; publicKeyB64: string };
  } catch {
    // ignore
  }
  const kp = await generateDropDeviceKeyPair();
  const created = {
    deviceId: `web-${crypto.randomUUID().slice(0, 8)}`,
    publicKeyB64: kp.publicKeyB64,
    secretKeyB64: kp.secretKeyB64,
  };
  localStorage.setItem(DEVICE_KEY, JSON.stringify(created));
  return { deviceId: created.deviceId, publicKeyB64: created.publicKeyB64 };
}

export async function syncDropDevicesWeb(): Promise<DropDeviceRecord[]> {
  const tok = getDropTokenState();
  if (!tok) throw new Error('Connect Google Drive in Cloudora Drop Settings first');
  const folders = await ensureDropDriveFolders(tok.accessToken);
  const self = await getOrCreateWebDropDevice();
  const selfRecord: DropDeviceRecord = {
    deviceId: self.deviceId,
    deviceName: 'Cloudora Web',
    platform: 'web',
    publicKeyX25519B64: self.publicKeyB64,
    keyVersion: 1,
    approved: true,
    revoked: false,
    lastSeenAtIso: new Date().toISOString(),
  };
  await upsertDropJsonFile(tok.accessToken, folders.deviceRegistryId, `${self.deviceId}.json`, selfRecord);
  const driveAgents = (await fetchApprovedDropDevicesWeb(tok.accessToken, folders.deviceRegistryId)).filter(
    (d) => d.platform === 'android-agent'
  );
  const driveById = new Map(driveAgents.map((d) => [d.deviceId, d]));
  let backendDevices: Array<{ id: string; deviceName?: string; status?: string }> = [];
  try {
    const devRes = await apiFetch<{ devices?: Array<{ id: string; deviceName?: string; status?: string }> }>('/api/devices');
    backendDevices = Array.isArray(devRes?.devices) ? devRes.devices : [];
  } catch {
    // Fallback to Drive-only list if backend unreachable
  }
  if (backendDevices.length === 0) return driveAgents;
  const merged: DropDeviceRecord[] = backendDevices.map((d) => {
    const drv = driveById.get(d.id);
    const isOnline = String(d.status || '').toLowerCase() === 'online';
    return {
      deviceId: d.id,
      deviceName: d.deviceName || drv?.deviceName || d.id,
      platform: isOnline ? 'android-agent · Online' : 'android-agent · Offline',
      publicKeyX25519B64: drv?.publicKeyX25519B64 || '',
      keyVersion: drv?.keyVersion || 1,
      approved: true,
      revoked: false,
      lastSeenAtIso: drv?.lastSeenAtIso || '',
    };
  });
  const backendIds = new Set(backendDevices.map((d) => d.id));
  for (const drv of driveAgents) {
    if (!backendIds.has(drv.deviceId)) merged.push(drv);
  }
  return merged;
}

export async function sendDropFilesWeb(
  files: File[],
  recipient: DropDeviceRecord,
  dailyLimitBytes: number = DROP_DEFAULT_DAILY_LIMIT_BYTES,
  onProgress?: (msg: string, pct: number) => void,
  accountId?: string
): Promise<DropTransferManifest> {
  const tok = getDropTokenState();
  if (!tok) throw new Error('Connect Google Drive in Cloudora Drop Settings first');
  if (files.length === 0) throw new Error('Select at least one photo or video');
  if (!recipient.approved || recipient.revoked) throw new Error('Recipient device is not approved');

  const totalSize = files.reduce((acc, f) => acc + f.size, 0);
  const folders = await ensureDropDriveFolders(tok.accessToken);
  await reserveDropDailyQuotaWeb(tok.accessToken, folders.rootId, totalSize, dailyLimitBytes);

  const self = await getOrCreateWebDropDevice();
  const transferId = `drop_${crypto.randomUUID()}`;
  const env = await wrapDropTransferKey(transferId, recipient.publicKeyX25519B64);
  const uploadedItems: DropFileItem[] = [];

  for (let i = 0; i < files.length; i++) {
    const file = files[i];
    const fileId = crypto.randomUUID().replace(/-/g, '');
    onProgress?.(`Encrypting ${file.name}...`, Math.round((i / files.length) * 100));
    const { cipherBlob, sha256Hex, cipherSize } = await encryptDropFileToBlob(env.transferKey, fileId, file);
    const isVideo = file.type.startsWith('video/') || /\.(mp4|mkv|mov|webm)$/i.test(file.name);
    const targetFolder = isVideo ? folders.mediaVideosId : folders.mediaImagesId;

    onProgress?.(`Uploading ${file.name} to Google Drive...`, Math.round(((i + 0.5) / files.length) * 100));
    const driveFileId = await uploadBlobResumableWeb(
      tok.accessToken,
      targetFolder,
      `${transferId}_${fileId}.cldrop`,
      cipherBlob
    );
    uploadedItems.push({
      fileId,
      fileName: file.name,
      mimeType: file.type || 'application/octet-stream',
      plainSize: file.size,
      cipherSize,
      sha256: sha256Hex,
      driveFileId,
      capturedAtMs: file.lastModified || Date.now(),
      mediaKind: isVideo ? 'video' : 'image',
    });
  }

  env.transferKey.fill(0);
  const nowIso = new Date().toISOString();
  const manifest: DropTransferManifest = {
    transferId,
    senderDeviceId: self.deviceId,
    receiverDeviceId: recipient.deviceId,
    createdAt: nowIso,
    updatedAt: nowIso,
    files: uploadedItems,
    totalSize,
    encrypted: true,
    encryptionVersion: 'drop-xchacha20-v1',
    senderEphemeralPubB64: env.senderEphemeralPubB64,
    wrappedTransferKeyB64: env.wrappedTransferKeyB64,
    checksum: uploadedItems.map((f) => f.sha256).join(':'),
    uploadStatus: 'READY',
    downloadStatus: 'CREATED',
    backupStatus: 'CREATED',
    cleanupStatus: 'disabled',
    protocolVersion: 1,
    revision: 2,
  };

  await upsertDropJsonFile(tok.accessToken, folders.manifestsId, `${transferId}.json`, manifest);
  await upsertDropJsonFile(tok.accessToken, folders.transfersIncomingId, `${recipient.deviceId}_${transferId}.json`, manifest);
  saveDropWebManifest(manifest);
  apiFetch('/api/devices/drop-dispatch', {
    method: 'POST',
    body: JSON.stringify({
      receiverDeviceId: recipient.deviceId,
      accountId: accountId || '',
      transferId,
      manifest,
    }),
  }).catch(() => {});
  onProgress?.('Transfer ready for recipient', 100);
  return manifest;
}
