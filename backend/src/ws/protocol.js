export const MSG = {
  // Device registration & lifecycle
  DEVICE_REGISTER: 'DEVICE_REGISTER',
  DEVICE_REGISTER_ACK: 'DEVICE_REGISTER_ACK',
  HEARTBEAT: 'HEARTBEAT',
  HEARTBEAT_ACK: 'HEARTBEAT_ACK',
  STORAGE_STATUS: 'STORAGE_STATUS',
  DEVICE_ONLINE: 'DEVICE_ONLINE',
  DEVICE_OFFLINE: 'DEVICE_OFFLINE',
  STORAGE_STATUS_UPDATE: 'STORAGE_STATUS_UPDATE',

  // File & storage operations (protocol constants for Milestone 1+)
  GET_STORAGE_STATUS: 'GET_STORAGE_STATUS',
  LIST_FILES: 'LIST_FILES',
  FILE_LIST_RESULT: 'FILE_LIST_RESULT',
  CREATE_FOLDER: 'CREATE_FOLDER',
  UPLOAD_START: 'UPLOAD_START',
  UPLOAD_CHUNK: 'UPLOAD_CHUNK',
  UPLOAD_PROGRESS: 'UPLOAD_PROGRESS',
  UPLOAD_COMPLETE: 'UPLOAD_COMPLETE',
  DOWNLOAD_REQUEST: 'DOWNLOAD_REQUEST',
  DOWNLOAD_RANGE_REQUEST: 'DOWNLOAD_RANGE_REQUEST',
  DOWNLOAD_CHUNK: 'DOWNLOAD_CHUNK',
  DOWNLOAD_COMPLETE: 'DOWNLOAD_COMPLETE',
  TRANSFER_CANCEL: 'TRANSFER_CANCEL',
  TRANSFER_CANCEL_RESULT: 'TRANSFER_CANCEL_RESULT',
  STAGE_TO_B2: 'STAGE_TO_B2',
  STAGE_TO_B2_RESULT: 'STAGE_TO_B2_RESULT',
  STAGE_TO_DRIVE_ON_DEMAND: 'STAGE_TO_DRIVE_ON_DEMAND',
  STAGE_TO_DRIVE_RESULT: 'STAGE_TO_DRIVE_RESULT',
  STAGE_TO_DRIVE_READY: 'STAGE_TO_DRIVE_READY',
  P2P_OFFER: 'P2P_OFFER',
  P2P_ANSWER: 'P2P_ANSWER',
  P2P_ICE_CANDIDATE: 'P2P_ICE_CANDIDATE',
  DELIVERY_AVAILABLE: 'DELIVERY_AVAILABLE',
  DELIVERY_ACK: 'DELIVERY_ACK',
  DELETE_FILE: 'DELETE_FILE',
  DELETE_FILES_BATCH: 'DELETE_FILES_BATCH',
  RENAME_FILE: 'RENAME_FILE',
  MOVE_FILE: 'MOVE_FILE',
  GET_THUMBNAIL: 'GET_THUMBNAIL',
  THUMBNAIL_RESULT: 'THUMBNAIL_RESULT',
  SYNC_INDEX: 'SYNC_INDEX',
  INDEX_SYNC: 'INDEX_SYNC',
  INDEX_SYNC_COMPLETE: 'INDEX_SYNC_COMPLETE',
  ERROR: 'ERROR',
};

const VALID_VOLUME_KEYS = new Set(['internal', 'microsd']);
const VALID_VOLUME_STATUSES = new Set([
  'mounted',
  'writable',
  'readable',
  'unmounted',
  'permission_required',
  'error',
]);

export function validateStorageVolumes(volumes) {
  if (!Array.isArray(volumes)) {
    return { valid: false, error: 'volumes must be an array' };
  }
  const seenKeys = new Set();
  const sanitized = [];

  for (const v of volumes) {
    if (!v || typeof v !== 'object') {
      return { valid: false, error: 'Each volume must be an object' };
    }
    if (!VALID_VOLUME_KEYS.has(v.volumeKey)) {
      return { valid: false, error: `Invalid volumeKey: ${v.volumeKey}` };
    }
    if (seenKeys.has(v.volumeKey)) {
      return { valid: false, error: `Duplicate volumeKey: ${v.volumeKey}` };
    }
    seenKeys.add(v.volumeKey);

    if (!VALID_VOLUME_STATUSES.has(v.status)) {
      return { valid: false, error: `Invalid volume status: ${v.status}` };
    }

    const totalBytes = Number(v.totalBytes ?? 0);
    const usedBytes = Number(v.usedBytes ?? 0);
    const availableBytes = Number(v.availableBytes ?? 0);

    if (
      !Number.isFinite(totalBytes) || totalBytes < 0 ||
      !Number.isFinite(usedBytes) || usedBytes < 0 ||
      !Number.isFinite(availableBytes) || availableBytes < 0
    ) {
      return { valid: false, error: `Invalid byte counts for volume ${v.volumeKey}` };
    }

    sanitized.push({
      volumeKey: v.volumeKey,
      label: typeof v.label === 'string' && v.label.trim() ? v.label.trim().slice(0, 64) : v.volumeKey,
      mountPath: typeof v.mountPath === 'string' ? v.mountPath.slice(0, 512) : null,
      status: v.status,
      writable: Boolean(v.writable),
      readable: Boolean(v.readable),
      totalBytes: Math.trunc(totalBytes),
      usedBytes: Math.trunc(usedBytes),
      availableBytes: Math.trunc(availableBytes),
      adapterType: v.adapterType === 'android_saf' ? 'android_saf' : 'termux_fs',
      details: v.details && typeof v.details === 'object' ? v.details : null,
    });
  }

  return { valid: true, volumes: sanitized };
}
