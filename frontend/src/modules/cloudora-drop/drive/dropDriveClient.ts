import { apiFetch } from '../../../api/client';
import { DROP_DEFAULT_DAILY_LIMIT_BYTES, DropConnectedGoogleAccount, DropDeviceRecord } from '../models/dropTypes';

const TOKEN_STORAGE_KEY = 'cloudora_drop_oauth_session';

interface DropOAuthTokenState {
  accessToken: string;
  expiresAtMs: number;
  email: string;
}

/**
 * Browser-side Google Drive API v3 client for Cloudora Drop.
 * Note: Browser sessionStorage is NOT equivalent to Android Keystore hardware-backed storage;
 * access tokens are kept ephemeral in sessionStorage for the active browser session only.
 */
export function getDropTokenState(): DropOAuthTokenState | null {
  try {
    const raw = sessionStorage.getItem(TOKEN_STORAGE_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as DropOAuthTokenState;
    if (!parsed.accessToken || Date.now() >= parsed.expiresAtMs) return null;
    return parsed;
  } catch {
    return null;
  }
}

export function clearDropTokenState(): void {
  sessionStorage.removeItem(TOKEN_STORAGE_KEY);
}

export async function fetchCloudoraDriveAccounts(): Promise<DropConnectedGoogleAccount[]> {
  const res = await apiFetch<{ gdrive?: { accounts?: DropConnectedGoogleAccount[] } }>('/api/delivery/usage');
  return Array.isArray(res?.gdrive?.accounts) ? res.gdrive.accounts : [];
}

export async function mintCloudoraDriveToken(accountId: string): Promise<DropOAuthTokenState> {
  const res = await apiFetch<{ ok?: boolean; email?: string; accessToken?: string; expiresInSec?: number }>(
    `/api/cloud/google-drive/accounts/${encodeURIComponent(accountId)}/token`,
    { method: 'POST' }
  );
  if (!res?.accessToken) {
    throw new Error('Backend did not return a Google Drive access token');
  }
  const state: DropOAuthTokenState = {
    accessToken: res.accessToken,
    expiresAtMs: Date.now() + Math.max(60, Number(res.expiresInSec || 3000) - 60) * 1000,
    email: res.email || '',
  };
  sessionStorage.setItem(TOKEN_STORAGE_KEY, JSON.stringify(state));
  return state;
}

export async function resolveCloudoraOAuthClientId(): Promise<string> {
  try {
    const res = await apiFetch<{ authUrl?: string }>(
      `/api/cloud/google-drive/auth-url?origin=${encodeURIComponent(window.location.origin)}`
    );
    if (!res?.authUrl) return '';
    return new URL(res.authUrl).searchParams.get('client_id') || '';
  } catch {
    return '';
  }
}

export function startWebGoogleDriveAuth(clientId: string, loginHintEmail?: string): void {
  const cleanId = clientId.trim();
  if (!cleanId) throw new Error('Google OAuth Client ID is not configured on Cloudora or Drop Settings');
  const redirectUri = `${window.location.origin}/?tab=drop`;
  const scope = 'https://www.googleapis.com/auth/drive.file openid email profile';
  const hint = (loginHintEmail || '').trim();
  const params = new URLSearchParams({
    client_id: cleanId,
    redirect_uri: redirectUri,
    response_type: 'token',
    scope,
    prompt: 'select_account',
  });
  if (hint) params.set('login_hint', hint);
  window.location.href = `https://accounts.google.com/o/oauth2/v2/auth?${params.toString()}`;
}

export async function consumeWebOAuthHashIfPresent(): Promise<DropOAuthTokenState | null> {
  if (!window.location.hash.includes('access_token=')) return getDropTokenState();
  const hashParams = new URLSearchParams(window.location.hash.replace(/^#/, ''));
  const accessToken = hashParams.get('access_token') || '';
  const expiresIn = Number(hashParams.get('expires_in') || '3600');
  if (!accessToken) return getDropTokenState();

  let email = '';
  try {
    const uRes = await fetch('https://openidconnect.googleapis.com/v1/userinfo', {
      headers: { Authorization: `Bearer ${accessToken}` },
    });
    if (uRes.ok) {
      const uJson = (await uRes.json()) as { email?: string };
      email = uJson.email || '';
    }
  } catch {
    // ignore
  }
  const state: DropOAuthTokenState = {
    accessToken,
    expiresAtMs: Date.now() + Math.max(60, expiresIn - 60) * 1000,
    email,
  };
  sessionStorage.setItem(TOKEN_STORAGE_KEY, JSON.stringify(state));
  window.history.replaceState(null, '', `${window.location.pathname}${window.location.search}`);
  return state;
}

async function ensureFolder(token: string, name: string, parentId?: string): Promise<string> {
  const q = `name='${name.replace(/'/g, "\\'")}' and mimeType='application/vnd.google-apps.folder' and trashed=false${
    parentId ? ` and '${parentId}' in parents` : ''
  }`;
  const listRes = await fetch(
    `https://www.googleapis.com/drive/v3/files?q=${encodeURIComponent(q)}&fields=files(id)&pageSize=1`,
    { headers: { Authorization: `Bearer ${token}` } }
  );
  if (listRes.ok) {
    const lj = (await listRes.json()) as { files?: Array<{ id: string }> };
    if (lj.files && lj.files.length > 0) return lj.files[0].id;
  }
  const createRes = await fetch('https://www.googleapis.com/drive/v3/files?fields=id', {
    method: 'POST',
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
    body: JSON.stringify({
      name,
      mimeType: 'application/vnd.google-apps.folder',
      ...(parentId ? { parents: [parentId] } : {}),
    }),
  });
  if (!createRes.ok) throw new Error(`Failed creating Drive folder ${name}`);
  const cj = (await createRes.json()) as { id: string };
  return cj.id;
}

export async function ensureDropDriveFolders(token: string) {
  const rootId = await ensureFolder(token, 'Cloudora-Drop');
  const devicesId = await ensureFolder(token, 'Devices', rootId);
  const transfersId = await ensureFolder(token, 'Transfers', rootId);
  const mediaId = await ensureFolder(token, 'Media', rootId);
  return {
    rootId,
    deviceRegistryId: await ensureFolder(token, 'Device-Registry', devicesId),
    devicePublicKeysId: await ensureFolder(token, 'Device-Public-Keys', devicesId),
    transfersIncomingId: await ensureFolder(token, 'Incoming', transfersId),
    manifestsId: await ensureFolder(token, 'Manifests', rootId),
    mediaImagesId: await ensureFolder(token, 'Images', mediaId),
    mediaVideosId: await ensureFolder(token, 'Videos', mediaId),
  };
}

export async function upsertDropJsonFile(
  token: string,
  folderId: string,
  name: string,
  payload: unknown
): Promise<string> {
  const q = `name='${name.replace(/'/g, "\\'")}' and '${folderId}' in parents and trashed=false`;
  const listRes = await fetch(
    `https://www.googleapis.com/drive/v3/files?q=${encodeURIComponent(q)}&fields=files(id)&pageSize=1`,
    { headers: { Authorization: `Bearer ${token}` } }
  );
  let fileId = '';
  if (listRes.ok) {
    const lj = (await listRes.json()) as { files?: Array<{ id: string }> };
    fileId = lj.files?.[0]?.id || '';
  }
  if (!fileId) {
    const cRes = await fetch('https://www.googleapis.com/drive/v3/files?fields=id', {
      method: 'POST',
      headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
      body: JSON.stringify({ name, mimeType: 'application/json', parents: [folderId] }),
    });
    if (!cRes.ok) throw new Error(`Create JSON ${name} failed`);
    fileId = ((await cRes.json()) as { id: string }).id;
  }
  const uRes = await fetch(`https://www.googleapis.com/upload/drive/v3/files/${fileId}?uploadType=media&fields=id`, {
    method: 'PATCH',
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });
  if (!uRes.ok) throw new Error(`Write JSON ${name} failed`);
  return fileId;
}

export async function reserveDropDailyQuotaWeb(
  token: string,
  rootId: string,
  bytes: number,
  limitBytes: number = DROP_DEFAULT_DAILY_LIMIT_BYTES
): Promise<void> {
  const dateUtc = new Date().toISOString().slice(0, 10);
  const name = `quota_${dateUtc}.json`;
  const q = `name='${name}' and '${rootId}' in parents and trashed=false`;
  const listRes = await fetch(
    `https://www.googleapis.com/drive/v3/files?q=${encodeURIComponent(q)}&fields=files(id)&pageSize=1`,
    { headers: { Authorization: `Bearer ${token}` } }
  );
  let used = 0;
  if (listRes.ok) {
    const lj = (await listRes.json()) as { files?: Array<{ id: string }> };
    const qId = lj.files?.[0]?.id;
    if (qId) {
      const dRes = await fetch(`https://www.googleapis.com/drive/v3/files/${qId}?alt=media`, {
        headers: { Authorization: `Bearer ${token}` },
      });
      if (dRes.ok) {
        const qJson = (await dRes.json()) as { reservedBytes?: number };
        used = Number(qJson.reservedBytes || 0);
      }
    }
  }
  if (used + bytes > limitBytes) {
    throw new Error(`Daily 10 GB application allowance exceeded (${used} / ${limitBytes} bytes)`);
  }
  await upsertDropJsonFile(token, rootId, name, {
    dateUtc,
    reservedBytes: used + bytes,
    updatedAtMs: Date.now(),
  });
}

export async function uploadBlobResumableWeb(
  token: string,
  folderId: string,
  fileName: string,
  blob: Blob,
  onProgress?: (loaded: number, total: number) => void
): Promise<string> {
  const initRes = await fetch('https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id', {
    method: 'POST',
    headers: {
      Authorization: `Bearer ${token}`,
      'Content-Type': 'application/json',
      'X-Upload-Content-Type': 'application/octet-stream',
      'X-Upload-Content-Length': String(blob.size),
    },
    body: JSON.stringify({ name: fileName, parents: [folderId] }),
  });
  if (!initRes.ok) throw new Error(`Resumable upload init failed (${initRes.status})`);
  const sessionUri = initRes.headers.get('Location');
  if (!sessionUri) throw new Error('Missing Drive upload Location');

  const putRes = await fetch(sessionUri, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/octet-stream' },
    body: blob,
  });
  if (!putRes.ok) throw new Error(`Resumable upload failed (${putRes.status})`);
  onProgress?.(blob.size, blob.size);
  const json = (await putRes.json()) as { id: string };
  return json.id;
}

export async function fetchApprovedDropDevicesWeb(token: string, deviceRegistryId: string): Promise<DropDeviceRecord[]> {
  const q = `'${deviceRegistryId}' in parents and trashed=false`;
  const res = await fetch(
    `https://www.googleapis.com/drive/v3/files?q=${encodeURIComponent(q)}&fields=files(id,name)&pageSize=50`,
    { headers: { Authorization: `Bearer ${token}` } }
  );
  if (!res.ok) return [];
  const lj = (await res.json()) as { files?: Array<{ id: string }> };
  const out: DropDeviceRecord[] = [];
  for (const f of lj.files || []) {
    try {
      const d = await fetch(`https://www.googleapis.com/drive/v3/files/${f.id}?alt=media`, {
        headers: { Authorization: `Bearer ${token}` },
      });
      if (!d.ok) continue;
      const rec = (await d.json()) as DropDeviceRecord;
      if (rec.approved && !rec.revoked && rec.publicKeyX25519B64) out.push(rec);
    } catch {
      // ignore invalid device file
    }
  }
  return out;
}
