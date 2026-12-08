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
  const bytes =
    payload instanceof Uint8Array
      ? payload
      : new Uint8Array(await payload.arrayBuffer());
  const total = bytes.byteLength;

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
    const slice = bytes.slice(offset, end);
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
    if (resp.ok || resp.status === 206) {
      return new Uint8Array(await resp.arrayBuffer());
    }
    directStatus = resp.status;
  } catch {
    directStatus = 0;
  }

  // Fallback to authenticated server Drive proxy when Google Drive returns 401/403 (or CORS failure)
  const fileMatch = /\/files\/([^/?]+)/.exec(downloadUrl);
  if (fileMatch && (directStatus === 403 || directStatus === 401 || directStatus === 0)) {
    const driveFileId = decodeURIComponent(fileMatch[1]);
    const proxyResp = await fetch(
      `/api/transfers/drive-proxy?driveFileId=${encodeURIComponent(driveFileId)}`,
      {
        method: 'GET',
        credentials: 'include',
        headers: rangeHdr ? { Range: rangeHdr } : {},
      }
    );
    if (proxyResp.ok || proxyResp.status === 206) {
      return new Uint8Array(await proxyResp.arrayBuffer());
    }
    throw new Error(`Google Drive proxy failed (${proxyResp.status})`);
  }

  throw new Error(`Google Drive direct fetch failed (${directStatus || 'network'})`);
}

const activeStagePulls = new Map<
  string,
  Promise<{
    downloadUrl: string;
    accessToken: string;
    driveFileId: string;
    isSegmentedWindow: boolean;
  }>
>();

/**
 * Triggers On-Demand Agent -> Google Drive push when a file is evicted from Drive and WebRTC/direct fails,
 * resolving as soon as STAGE_TO_DRIVE_READY arrives or polling returns download credentials.
 * Coalesces concurrent in-tab triggers so the Agent phone uploads only once.
 */
export async function triggerOnDemandDrivePull(
  deviceId: string,
  volumeKey: string,
  fileId: string,
  offset = 0,
  length = 0,
  forceRestage = false
): Promise<{
  downloadUrl: string;
  accessToken: string;
  driveFileId: string;
  isSegmentedWindow: boolean;
}> {
  const flightKey = `${deviceId}:${volumeKey}:${fileId}:${offset}:${length}:${Boolean(forceRestage)}`;
  const existing = activeStagePulls.get(flightKey);
  if (existing) return existing;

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
      return {
        downloadUrl: String(initJson.downloadUrl),
        accessToken: String(initJson.accessToken || ''),
        driveFileId: String(initJson.driveFileId || ''),
        isSegmentedWindow: Boolean(initJson.isSegmentedWindow),
      };
    }
    const targetRequestId = String(initJson.requestId || '');

    // Wait up to 60s for the WebSocket STAGE_TO_DRIVE_READY event, with status polling
    return await new Promise<{
      downloadUrl: string;
      accessToken: string;
      driveFileId: string;
      isSegmentedWindow: boolean;
    }>((resolve, reject) => {
      let settled = false;
      const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
      const ws = new WebSocket(`${proto}//${window.location.host}/ws/client`);

      const cleanup = () => {
        try {
          ws.close();
        } catch {
          // ignore
        }
        window.clearTimeout(timer);
        window.clearInterval(pollTimer);
      };

      const timer = window.setTimeout(() => {
        if (!settled) {
          settled = true;
          cleanup();
          reject(new Error('Timed out waiting for Agent on-demand Drive upload'));
        }
      }, 60_000);

      const pollTimer = window.setInterval(async () => {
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
                resolve({
                  downloadUrl: st.downloadUrl,
                  accessToken: st.accessToken || '',
                  driveFileId: st.driveFileId || '',
                  isSegmentedWindow: false,
                });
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
                resolve({
                  downloadUrl: data.downloadUrl,
                  accessToken: data.accessToken || '',
                  driveFileId: data.driveFileId || '',
                  isSegmentedWindow: false,
                });
              }
            }
          }
        } catch {
          // ignore poll error
        }
      }, 1200);

      ws.onmessage = (evt) => {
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
            resolve({
              downloadUrl: msg.downloadUrl,
              accessToken: msg.accessToken || '',
              driveFileId: msg.driveFileId || '',
              isSegmentedWindow: Boolean(msg.isSegmentedWindow),
            });
          }
        } catch {
          // ignore parse
        }
      };
    });
  })().finally(() => {
    activeStagePulls.delete(flightKey);
  });

  activeStagePulls.set(flightKey, task);
  return task;
}
