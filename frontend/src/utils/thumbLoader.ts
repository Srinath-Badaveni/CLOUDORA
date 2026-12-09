import { apiFetch } from '../api/client';
import { decryptThumbnail } from '../crypto/e2ee';
import { FileEntry } from '../types';
import { downloadFromDriveDirect } from './googleDriveClient';
import {
  deleteCachedThumbnail,
  getCachedThumbnail,
  putCachedThumbnail,
  putCachedThumbnailsBatch,
} from './localMediaCache';
import { decryptEntryForViewer, VaultKeyAccess } from './mediaDecrypt';

const MAX_MEM_URLS = 800;
const MAX_CONCURRENT = 12;
const MAX_PACK_BYTES = 28 * 1024 * 1024;

const urlMemoryLru = new Map<string, string>();
const inFlight = new Map<string, Promise<string | null>>();
const packBytesCache = new Map<string, Uint8Array>();
const packInflight = new Map<string, Promise<Uint8Array | null>>();
let packBytesTotal = 0;

const thumbReadyListeners = new Map<string, Set<(url: string) => void>>();
let pendingIdbWrites: Array<{ key: string; blob: Blob }> = [];
let pendingIdbTimer: number | null = null;

function putPackBytes(packId: string, bytes: Uint8Array) {
  if (!bytes || bytes.byteLength === 0 || bytes.byteLength > 16 * 1024 * 1024) return;
  const existing = packBytesCache.get(packId);
  if (existing) {
    packBytesTotal -= existing.byteLength;
    packBytesCache.delete(packId);
  }
  packBytesCache.set(packId, bytes);
  packBytesTotal += bytes.byteLength;
  while (packBytesTotal > MAX_PACK_BYTES && packBytesCache.size > 0) {
    const oldest = packBytesCache.keys().next().value;
    if (!oldest) break;
    const oldBytes = packBytesCache.get(oldest);
    packBytesCache.delete(oldest);
    if (oldBytes) packBytesTotal -= oldBytes.byteLength;
  }
}

function notifyThumbReady(key: string, url: string) {
  const listeners = thumbReadyListeners.get(key);
  if (!listeners) return;
  for (const cb of listeners) {
    try {
      cb(url);
    } catch {
      // ignore listener error
    }
  }
}

export function subscribeThumbReady(key: string, cb: (url: string) => void): () => void {
  let set = thumbReadyListeners.get(key);
  if (!set) {
    set = new Set();
    thumbReadyListeners.set(key, set);
  }
  set.add(cb);
  return () => {
    const cur = thumbReadyListeners.get(key);
    if (cur) {
      cur.delete(cb);
      if (cur.size === 0) thumbReadyListeners.delete(key);
    }
  };
}

function flushIdbThumbBatch() {
  if (pendingIdbTimer !== null) {
    window.clearTimeout(pendingIdbTimer);
    pendingIdbTimer = null;
  }
  if (pendingIdbWrites.length === 0) return;
  const batch = pendingIdbWrites.splice(0, pendingIdbWrites.length);
  void putCachedThumbnailsBatch(batch);
}

function queueIdbThumbWrite(key: string, blob: Blob) {
  pendingIdbWrites.push({ key, blob });
  if (pendingIdbWrites.length >= 32) {
    flushIdbThumbBatch();
  } else if (pendingIdbTimer === null) {
    pendingIdbTimer = window.setTimeout(flushIdbThumbBatch, 45);
  }
}

let activeCount = 0;
const queue: Array<() => void> = [];

function putMemUrl(key: string, url: string) {
  if (urlMemoryLru.has(key)) urlMemoryLru.delete(key);
  urlMemoryLru.set(key, url);
  notifyThumbReady(key, url);
  if (urlMemoryLru.size > MAX_MEM_URLS) {
    const oldest = urlMemoryLru.keys().next().value;
    if (oldest) {
      const oldUrl = urlMemoryLru.get(oldest);
      urlMemoryLru.delete(oldest);
      if (oldUrl) URL.revokeObjectURL(oldUrl);
    }
  }
}

async function fetchEncryptedThumbPack(packId: string): Promise<Uint8Array | null> {
  const cached = packBytesCache.get(packId);
  if (cached) {
    packBytesCache.delete(packId);
    packBytesCache.set(packId, cached);
    return cached;
  }
  const existing = packInflight.get(packId);
  if (existing) return existing;

  const job = (async () => {
    try {
      const resp = await fetch(`/api/files/thumb-pack/${encodeURIComponent(packId)}`, {
        credentials: 'include',
      });
      if (!resp.ok) return null;
      const arr = await resp.arrayBuffer();
      const bytes = new Uint8Array(arr);
      if (bytes.byteLength > 0) putPackBytes(packId, bytes);
      return bytes;
    } catch {
      return null;
    } finally {
      packInflight.delete(packId);
    }
  })();

  packInflight.set(packId, job);
  return job;
}

async function decryptThumbWithFallback(
  vrk: Uint8Array,
  cipher: string,
  entry: FileEntry,
  vaultCtx?: VaultKeyAccess
): Promise<Uint8Array> {
  try {
    return await decryptThumbnail(vrk, cipher, entry.entryId!);
  } catch (err) {
    if (vaultCtx && entry.vaultId) {
      const vk = vaultCtx.getVaultKeyById(entry.vaultId, entry.vaultKeyVersion || entry.keyVersion || 1);
      if (vk) {
        return decryptThumbnail(vk, cipher, entry.entryId!);
      }
    }
    throw err;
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

export async function evictCachedThumbnail(deviceId: string, volumeKey: string, entryId: string): Promise<void> {
  const key = `${deviceId || 'dev'}:${volumeKey}:${entryId || ''}`;
  const existing = urlMemoryLru.get(key);
  if (existing) {
    urlMemoryLru.delete(key);
    URL.revokeObjectURL(existing);
  }
  await deleteCachedThumbnail(key);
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
        const bytes = await downloadFromDriveDirect(
          resp.downloadUrl,
          resp.accessToken,
          Math.max(0, Number(resp.byteOffset || 0)),
          Math.max(0, Number(resp.byteLength || 0))
        );
        return new TextDecoder().decode(bytes);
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

function isImageEntryForThumbFallback(entry: FileEntry): boolean {
  if (entry.mediaKind === 'video' || entry.mimeCategory === 'video') return false;
  const isImage =
    entry.mediaKind === 'photo' ||
    entry.mimeCategory === 'image' ||
    /\.(jpe?g|png|webp|gif|bmp|avif|heic|heif)$/i.test(entry.name || '');
  return isImage && (entry.size || 0) <= 14 * 1024 * 1024;
}

async function generateThumbFromDecryptedBlob(blob: Blob): Promise<Blob | null> {
  try {
    const bmp = await createImageBitmap(blob);
    const maxDim = 280;
    const scale = Math.min(1, maxDim / Math.max(bmp.width || 1, bmp.height || 1));
    const canvas = document.createElement('canvas');
    canvas.width = Math.max(1, Math.round(bmp.width * scale));
    canvas.height = Math.max(1, Math.round(bmp.height * scale));
    const ctx = canvas.getContext('2d');
    if (!ctx) {
      bmp.close();
      return blob;
    }
    ctx.drawImage(bmp, 0, 0, canvas.width, canvas.height);
    bmp.close();
    const out = await new Promise<Blob | null>((res) => {
      canvas.toBlob(
        (b) => {
          if (b) return res(b);
          canvas.toBlob((jb) => res(jb), 'image/jpeg', 0.78);
        },
        'image/webp',
        0.78
      );
    });
    return out || blob;
  } catch {
    return blob;
  }
}

export async function loadDecryptedThumbnail(
  entry: FileEntry,
  vrk: Uint8Array | null,
  signal?: AbortSignal,
  vaultCtx?: VaultKeyAccess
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

    // Fast path: packed Google Drive thumbnail sprite — coalesces all tiles in a pack into 1 fetch
    if (entry.thumbPackDriveId && entry.thumbLength && entry.thumbLength > 0) {
      try {
        const packBytes = await fetchEncryptedThumbPack(entry.thumbPackDriveId);
        if (packBytes && !signal?.aborted) {
          const off = Math.max(0, Number(entry.thumbOffset || 0));
          const len = Number(entry.thumbLength);
          if (off + len <= packBytes.byteLength) {
            const cipherStr = new TextDecoder().decode(packBytes.subarray(off, off + len));
            const plainBytes = await decryptThumbWithFallback(vrk, cipherStr, entry, vaultCtx);
            const blob = new Blob([new Uint8Array(plainBytes)], { type: 'image/jpeg' });
            queueIdbThumbWrite(key, blob);
            const url = URL.createObjectURL(blob);
            putMemUrl(key, url);
            inFlight.delete(key);
            return url;
          }
        }
      } catch {
        // Fall through seamlessly to singleton retry path below
      }
    }

    await acquireSlot();
    try {
      if (signal?.aborted) return null;
      const lowerName = (entry.name || '').toLowerCase();
      const isMediaLike =
        Boolean(entry.thumbInDrive) ||
        entry.mediaKind === 'photo' ||
        entry.mediaKind === 'video' ||
        entry.mimeCategory === 'image' ||
        entry.mimeCategory === 'video' ||
        /\.(jpe?g|png|webp|gif|bmp|avif|heic|heif|mp4|mkv|webm|mov|avi|3gp|m4v|pdf)$/i.test(lowerName);
      if (!isMediaLike) {
        return null;
      }
      const cipher = await fetchThumbCipherWithRetry(entry.deviceId!, entry.volumeKey, entry.entryId!, signal);
      if (cipher && !signal?.aborted) {
        const plainBytes = await decryptThumbWithFallback(vrk, cipher, entry, vaultCtx);
        const blob = new Blob([new Uint8Array(plainBytes)], { type: 'image/jpeg' });
        queueIdbThumbWrite(key, blob);
        const url = URL.createObjectURL(blob);
        putMemUrl(key, url);
        return url;
      }

      // On-demand fallback for E2EE images missing a pre-stored thumbnail (matches Files tab)
      if (!signal?.aborted && vaultCtx && isImageEntryForThumbFallback(entry)) {
        const { blob } = await decryptEntryForViewer(entry, vrk, vaultCtx);
        if (signal?.aborted) return null;
        const resized = (await generateThumbFromDecryptedBlob(blob)) || blob;
        await putCachedThumbnail(key, resized);
        const url = URL.createObjectURL(resized);
        putMemUrl(key, url);
        return url;
      }
      return null;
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

export function prefetchNearbyThumbnails(
  entries: FileEntry[],
  vrk: Uint8Array | null,
  limit = 120,
  vaultCtx?: VaultKeyAccess
): void {
  if (!vrk || entries.length === 0) return;

  const packedByPackId = new Map<string, FileEntry[]>();
  const singletons: FileEntry[] = [];
  let count = 0;

  for (const e of entries) {
    if (count >= limit) break;
    if (!e.entryId || !e.deviceId) continue;
    const key = thumbCacheKey(e);
    if (urlMemoryLru.has(key) || inFlight.has(key)) continue;
    count++;
    if (e.thumbPackDriveId && e.thumbLength && e.thumbLength > 0) {
      let arr = packedByPackId.get(e.thumbPackDriveId);
      if (!arr) {
        arr = [];
        packedByPackId.set(e.thumbPackDriveId, arr);
      }
      arr.push(e);
    } else {
      singletons.push(e);
    }
  }

  // Prefetch & unpack entire pack blobs in 1 request per pack
  if (packedByPackId.size > 0) {
    const packEntries = Array.from(packedByPackId.entries());
    const concurrency = Math.min(4, packEntries.length);
    let cursor = 0;
    const worker = async () => {
      while (cursor < packEntries.length) {
        const idx = cursor++;
        const [packId, group] = packEntries[idx];
        try {
          const packBytes = await fetchEncryptedThumbPack(packId);
          if (!packBytes) continue;
          const decoder = new TextDecoder();
          const batchToStore: Array<{ key: string; blob: Blob }> = [];

          // Decrypt all needed items from this pack in parallel micro-batches
          const chunk = 24;
          for (let i = 0; i < group.length; i += chunk) {
            await Promise.all(
              group.slice(i, i + chunk).map(async (e) => {
                const key = thumbCacheKey(e);
                if (urlMemoryLru.has(key)) return;
                const existingIdb = await getCachedThumbnail(key);
                if (existingIdb) {
                  putMemUrl(key, URL.createObjectURL(existingIdb));
                  return;
                }
                const off = Math.max(0, Number(e.thumbOffset || 0));
                const len = Number(e.thumbLength || 0);
                if (len <= 0 || off + len > packBytes.byteLength) return;
                const cipherStr = decoder.decode(packBytes.subarray(off, off + len));
                const plainBytes = await decryptThumbWithFallback(vrk, cipherStr, e, vaultCtx);
                const blob = new Blob([new Uint8Array(plainBytes)], { type: 'image/jpeg' });
                putMemUrl(key, URL.createObjectURL(blob));
                batchToStore.push({ key, blob });
              })
            );
          }
          if (batchToStore.length > 0) {
            void putCachedThumbnailsBatch(batchToStore);
          }
        } catch {
          // fallback handled by individual tile intersection
        }
      }
    };
    for (let i = 0; i < concurrency; i++) void worker();
  }

  for (const e of singletons.slice(0, 12)) {
    void loadDecryptedThumbnail(e, vrk, undefined, vaultCtx);
  }
}
