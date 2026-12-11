import { createClientWebSocket } from '../api/client';

const DRIVE_CHUNK_SIZE = 4 * 1024 * 1024; // Exact multiple of 256 KiB required by Google Drive resumable API

/**
 * Uploads an encrypted payload directly from Browser -> Google Drive (0 bytes through Render)
 * using 256 KiB-aligned resumable chunks.
 */
export async function uploadToDriveResumable(
  sessionUri: string,
  payload: Blob | Uint8Array,
  onProgress?: (uploadedBytes: number, totalBytes: number) => void
): Promise<{ id: string; size?: string }> {
  const isBytes = payload instanceof Uint8Array;
  const total = isBytes ? payload.byteLength : payload.size;

  if (total === 0) {
    const resp = await fetch(sessionUri, {
      method: 'PUT',
      headers: {
        'Content-Type': 'application/octet-stream',
        'Content-Length': '0',
      },
      body: new Uint8Array(0),
    });
    if (!resp.ok) throw new Error(`Google Drive empty upload failed (${resp.status})`);
    return await resp.json();
  }

  let offset = 0;
  while (offset < total) {
    const end = Math.min(total, offset + DRIVE_CHUNK_SIZE);
    let slice: Blob;
    if (isBytes) {
      const buffer = new ArrayBuffer(end - offset);
      new Uint8Array(buffer).set(payload.subarray(offset, end));
      slice = new Blob([buffer], { type: 'application/octet-stream' });
    } else {
      slice = payload.slice(offset, end);
    }
    const resp = await fetch(sessionUri, {
      method: 'PUT',
      headers: {
        'Content-Type': 'application/octet-stream',
        'Content-Range': `bytes ${offset}-${end - 1}/${total}`,
      },
      body: slice,
    });

    if (resp.status === 308) {
      offset = end;
      onProgress?.(offset, total);
      continue;
    }
    if (resp.ok || resp.status === 200 || resp.status === 201) {
      onProgress?.(total, total);
      return await resp.json();
    }
    const errText = await resp.text().catch(() => '');
    throw new Error(`Google Drive upload failed (${resp.status}): ${errText.slice(0, 180)}`);
  }

  throw new Error('Google Drive upload ended without confirmation');
}

/**
 * Fetches encrypted bytes (or a packed byte-range slice) directly from Google Drive.
 */
export async function downloadFromDriveDirect(
  downloadUrl: string,
  accessToken: string,
  byteOffset = 0,
  byteLength = 0
): Promise<Uint8Array> {
  const headers: Record<string, string> = {};
  if (accessToken) {
    headers.Authorization = `Bearer ${accessToken}`;
  }
  const rangeHdr = byteLength > 0 ? `bytes=${byteOffset}-${byteOffset + byteLength - 1}` : '';
  if (rangeHdr) {
    headers.Range = rangeHdr;
  }

  let directStatus = 0;
  try {
    const resp = await fetch(downloadUrl, { method: 'GET', headers });
    if ((!rangeHdr && resp.ok) || resp.status === 206) {
      const bytes = new Uint8Array(await resp.arrayBuffer());
      if (rangeHdr && bytes.byteLength !== byteLength) {
        throw new Error(`Google Drive range returned ${bytes.byteLength} bytes; expected ${byteLength}`);
      }
      return bytes;
    }
    directStatus = resp.status;
    await resp.body?.cancel();
  } catch {
    directStatus = 0;
  }

  // Fallback to authenticated server Drive proxy when Google Drive returns 401/403, ignores Range, or CORS fails.
  const fileMatch = /\/files\/([^/?]+)/.exec(downloadUrl);
  if (fileMatch && (directStatus === 403 || directStatus === 401 || directStatus === 0 || (rangeHdr && directStatus === 200))) {
    const driveFileId = decodeURIComponent(fileMatch[1]);
    const proxyResp = await fetch(
      `/api/transfers/drive-proxy?driveFileId=${encodeURIComponent(driveFileId)}`,
      {
        method: 'GET',
        credentials: 'include',
        headers: rangeHdr ? { Range: rangeHdr } : {},
      }
    );
    if ((!rangeHdr && proxyResp.ok) || proxyResp.status === 206) {
      const bytes = new Uint8Array(await proxyResp.arrayBuffer());
      if (rangeHdr && bytes.byteLength !== byteLength) {
        throw new Error(`Google Drive proxy range returned ${bytes.byteLength} bytes; expected ${byteLength}`);
      }
      return bytes;
    }
    await proxyResp.body?.cancel();
    throw new Error(`Google Drive proxy failed (${proxyResp.status})`);
  }

  throw new Error(`Google Drive direct fetch failed (${directStatus || 'network'})`);
}

export interface OnDemandPullResult {
  downloadUrl: string;
  accessToken: string;
  driveFileId: string;
  isSegmentedWindow: boolean;
  encryptionVersion?: string;
  wrappedFek?: string;
  keyVersion?: number;
  vaultId?: string;
  keyWrapNonce?: string;
  vaultKeyVersion?: number;
  frameSize?: number;
  streamHeader?: string;
}

const activeStagePulls = new Map<string, Promise<OnDemandPullResult>>();

/**
 * Triggers On-Demand Agent -> Google Drive push when a file is evicted from Drive and WebRTC/direct fails,
 * resolving as soon as STAGE_TO_DRIVE_READY arrives or fast adaptive polling returns download credentials.
 * Coalesces concurrent in-tab triggers so the Agent phone uploads only once.
 */
export async function triggerOnDemandDrivePull(
  deviceId: string,
  volumeKey: string,
  fileId: string,
  offset = 0,
  length = 0,
  forceRestage = false
): Promise<OnDemandPullResult> {
  const flightKey = `${deviceId}:${volumeKey}:${fileId}:${offset}:${length}:${Boolean(forceRestage)}`;
  const existing = activeStagePulls.get(flightKey);
  if (existing) return existing;

  const mapEnvelope = (src: any): OnDemandPullResult => ({
    downloadUrl: String(src.downloadUrl),
    accessToken: String(src.accessToken || ''),
    driveFileId: String(src.driveFileId || ''),
    isSegmentedWindow: Boolean(src.isSegmentedWindow),
    ...(src.encryptionVersion ? { encryptionVersion: String(src.encryptionVersion) } : {}),
    ...(src.wrappedFek ? { wrappedFek: String(src.wrappedFek) } : {}),
    ...(src.keyVersion ? { keyVersion: Number(src.keyVersion) } : {}),
    ...(src.vaultId ? { vaultId: String(src.vaultId) } : {}),
    ...(src.keyWrapNonce ? { keyWrapNonce: String(src.keyWrapNonce) } : {}),
    ...(src.vaultKeyVersion ? { vaultKeyVersion: Number(src.vaultKeyVersion) } : {}),
    ...(src.frameSize ? { frameSize: Number(src.frameSize) } : {}),
    ...(src.streamHeader !== undefined ? { streamHeader: String(src.streamHeader) } : {}),
  });

  const task = (async () => {
    const initResp = await fetch('/api/transfers/on-demand-stage', {
      method: 'POST',
      credentials: 'include',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ deviceId, volumeKey, fileId, offset, length, forceRestage, missingOnCloud: Boolean(forceRestage) }),
    });
    if (!initResp.ok) {
      const err = await initResp.json().catch(() => ({}));
      throw new Error(err.error || `On-demand Drive pull failed (${initResp.status})`);
    }
    const initJson = await initResp.json();
    if (initJson.alreadyReady && initJson.downloadUrl) {
      return mapEnvelope(initJson);
    }
    const targetRequestId = String(initJson.requestId || '');

    // Wait up to 60s for the WebSocket STAGE_TO_DRIVE_READY event, with fast adaptive status polling
    return await new Promise<OnDemandPullResult>((resolve, reject) => {
      let settled = false;
      let ws: WebSocket | null = null;
      const earlyTimers: number[] = [];

      const cleanup = () => {
        try {
          ws?.close();
        } catch {
          // ignore
        }
        window.clearTimeout(timer);
        window.clearInterval(pollTimer);
        for (const t of earlyTimers) window.clearTimeout(t);
      };

      const timer = window.setTimeout(() => {
        if (!settled) {
          settled = true;
          cleanup();
          reject(new Error('Timed out waiting for Agent on-demand Drive upload'));
        }
      }, 60_000);

      const pollOnce = async () => {
        if (settled) return;
        try {
          if (targetRequestId) {
            const stRes = await fetch(`/api/transfers/on-demand-status?requestId=${encodeURIComponent(targetRequestId)}`, {
              credentials: 'include',
            });
            if (stRes.ok) {
              const st = await stRes.json();
              if (st.status === 'error') {
                settled = true;
                cleanup();
                reject(new Error(st.error || 'Agent cloud staging failed'));
                return;
              }
              if (st.status === 'ready' && st.downloadUrl) {
                settled = true;
                cleanup();
                resolve(mapEnvelope(st));
                return;
              }
            }
          } else {
            const res = await fetch('/api/transfers/resolve-source', {
              method: 'POST',
              credentials: 'include',
              headers: { 'Content-Type': 'application/json' },
              body: JSON.stringify({ deviceId, volumeKey, fileId }),
            });
            if (res.ok) {
              const data = await res.json();
              if (
                (data.mode === 'gdrive_direct' && data.downloadUrl && data.accessToken) ||
                (data.mode === 's3_direct' && data.downloadUrl)
              ) {
                settled = true;
                cleanup();
                resolve(mapEnvelope(data));
              }
            }
          }
        } catch {
          // ignore poll error
        }
      };

      // Quick adaptive probes at 250ms & 600ms catch 2-5MB photos immediately before the 900ms interval
      earlyTimers.push(window.setTimeout(() => void pollOnce(), 250));
      earlyTimers.push(window.setTimeout(() => void pollOnce(), 600));
      const pollTimer = window.setInterval(() => void pollOnce(), 900);

      void createClientWebSocket()
        .then((socket) => {
          if (settled) {
            socket.close();
            return;
          }
          ws = socket;
          socket.onmessage = (evt) => {
            if (settled) return;
            try {
              const msg = JSON.parse(String(evt.data || '{}'));
              if (
                msg.type === 'STAGE_TO_DRIVE_FAILED' &&
                (!targetRequestId || !msg.requestId || msg.requestId === targetRequestId)
              ) {
                settled = true;
                cleanup();
                reject(new Error(msg.error || 'Agent cloud staging failed'));
                return;
              }
              if (
                msg.type === 'STAGE_TO_DRIVE_READY' &&
                msg.fileId === fileId &&
                (!targetRequestId || !msg.requestId || msg.requestId === targetRequestId)
              ) {
                settled = true;
                cleanup();
                resolve(mapEnvelope(msg));
              }
            } catch {
              // ignore parse
            }
          };
          socket.onerror = () => {
            if (!settled) void pollOnce();
          };
        })
        .catch((err) => {
          if (!settled) {
            settled = true;
            cleanup();
            reject(err);
          }
        });
    });
  })().finally(() => {
    activeStagePulls.delete(flightKey);
  });

  activeStagePulls.set(flightKey, task);
  return task;
}
