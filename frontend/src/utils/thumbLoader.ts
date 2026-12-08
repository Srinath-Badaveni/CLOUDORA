import { apiFetch } from '../api/client';
import { decryptThumbnail } from '../crypto/e2ee';
import { FileEntry } from '../types';
import { getCachedThumbnail, putCachedThumbnail } from './localMediaCache';

const MAX_MEM_URLS = 400;
const MAX_CONCURRENT = 6;

const urlMemoryLru = new Map<string, string>();
const inFlight = new Map<string, Promise<string | null>>();

let activeCount = 0;
const queue: Array<() => void> = [];

function putMemUrl(key: string, url: string) {
  if (urlMemoryLru.has(key)) urlMemoryLru.delete(key);
  urlMemoryLru.set(key, url);
  if (urlMemoryLru.size > MAX_MEM_URLS) {
    const oldest = urlMemoryLru.keys().next().value;
    if (oldest) {
      const oldUrl = urlMemoryLru.get(oldest);
      urlMemoryLru.delete(oldest);
      if (oldUrl) URL.revokeObjectURL(oldUrl);
    }
  }
}

async function acquireSlot(): Promise<void> {
  if (activeCount < MAX_CONCURRENT) {
    activeCount++;
    return;
  }
  await new Promise<void>((resolve) => {
    queue.push(resolve);
  });
}

function releaseSlot() {
  const next = queue.shift();
  if (next) {
    next();
  } else {
    activeCount = Math.max(0, activeCount - 1);
  }
}

export function thumbCacheKey(entry: Pick<FileEntry, 'deviceId' | 'volumeKey' | 'entryId'>): string {
  return `${entry.deviceId || 'dev'}:${entry.volumeKey}:${entry.entryId || ''}`;
}

export function getPeekedMemoryThumb(key: string): string | null {
  const existing = urlMemoryLru.get(key);
  if (!existing) return null;
  urlMemoryLru.delete(key);
  urlMemoryLru.set(key, existing);
  return existing;
}

async function fetchThumbCipherWithRetry(
  deviceId: string,
  volumeKey: string,
  entryId: string,
  signal?: AbortSignal
): Promise<string | null> {
  const qs = `deviceId=${encodeURIComponent(deviceId)}&volumeKey=${encodeURIComponent(volumeKey)}&entryId=${encodeURIComponent(entryId)}`;
  for (let attempt = 0; attempt < 2; attempt++) {
    if (signal?.aborted) return null;
    try {
      const resp = await apiFetch<{
        provider?: string;
        encryptedThumb?: string;
        downloadUrl?: string;
        accessToken?: string;
        byteOffset?: number;
        byteLength?: number;
      }>(`/api/files/thumbnail?${qs}`, { signal });

      if (resp.provider === 'gdrive' && resp.downloadUrl && resp.accessToken) {
        const headers: Record<string, string> = { Authorization: `Bearer ${resp.accessToken}` };
        const byteLen = Number(resp.byteLength || 0);
        if (byteLen > 0) {
          const start = Math.max(0, Number(resp.byteOffset || 0));
          headers.Range = `bytes=${start}-${start + byteLen - 1}`;
        }
        const driveResp = await fetch(resp.downloadUrl, { headers, signal });
        if (!driveResp.ok) throw new Error(`Drive thumb HTTP ${driveResp.status}`);
        return await driveResp.text();
      }
      if (resp.encryptedThumb) return resp.encryptedThumb;
      return null;
    } catch (err) {
      if (signal?.aborted) return null;
      const msg = err instanceof Error ? err.message : '';
      if (attempt === 0 && /429|50\d|network|timeout/i.test(msg)) {
        await new Promise((r) => setTimeout(r, 350));
        continue;
      }
      return null;
    }
  }
  return null;
}

export async function loadDecryptedThumbnail(
  entry: FileEntry,
  vrk: Uint8Array | null,
  signal?: AbortSignal
): Promise<string | null> {
  if (!entry.entryId || !entry.deviceId || !vrk) return null;
  const key = thumbCacheKey(entry);
  const memHit = getPeekedMemoryThumb(key);
  if (memHit) return memHit;

  const existingPromise = inFlight.get(key);
  if (existingPromise) return existingPromise;

  const task = (async () => {
    const idbBlob = await getCachedThumbnail(key);
    if (idbBlob) {
      const url = URL.createObjectURL(idbBlob);
      putMemUrl(key, url);
      return url;
    }
    if (signal?.aborted) return null;

    await acquireSlot();
    try {
      if (signal?.aborted) return null;
      const cipher = await fetchThumbCipherWithRetry(entry.deviceId!, entry.volumeKey, entry.entryId!, signal);
      if (!cipher || signal?.aborted) return null;
      const plainBytes = await decryptThumbnail(vrk, cipher, entry.entryId!);
      const blob = new Blob([new Uint8Array(plainBytes)], { type: 'image/jpeg' });
      await putCachedThumbnail(key, blob);
      const url = URL.createObjectURL(blob);
      putMemUrl(key, url);
      return url;
    } catch {
      return null;
    } finally {
      releaseSlot();
      inFlight.delete(key);
    }
  })();

  inFlight.set(key, task);
  return task;
}

export function prefetchNearbyThumbnails(entries: FileEntry[], vrk: Uint8Array | null, limit = 12): void {
  if (!vrk || entries.length === 0) return;
  let scheduled = 0;
  for (const e of entries) {
    if (scheduled >= limit) break;
    if (!e.entryId || !e.deviceId) continue;
    const key = thumbCacheKey(e);
    if (urlMemoryLru.has(key) || inFlight.has(key)) continue;
    scheduled++;
    void loadDecryptedThumbnail(e, vrk);
  }
}
