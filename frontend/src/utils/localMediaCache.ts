import { FileEntry } from '../types';

const DB_NAME = 'cloudora-media-cache';
const DB_VERSION = 2;
const STORE_THUMBS = 'thumbs';
const STORE_BLOBS = 'blobs';
const STORE_CATALOG = 'catalog_snapshots';
const MAX_THUMB_ENTRIES = 1500;
const MAX_BLOB_ENTRIES = 120;

let dbPromise: Promise<IDBDatabase> | null = null;

function openDb(): Promise<IDBDatabase> {
  if (typeof indexedDB === 'undefined') {
    return Promise.reject(new Error('IndexedDB unavailable'));
  }
  if (dbPromise) return dbPromise;
  dbPromise = new Promise((resolve, reject) => {
    const req = indexedDB.open(DB_NAME, DB_VERSION);
    req.onupgradeneeded = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains(STORE_THUMBS)) {
        db.createObjectStore(STORE_THUMBS);
      }
      if (!db.objectStoreNames.contains(STORE_BLOBS)) {
        const store = db.createObjectStore(STORE_BLOBS, { keyPath: 'key' });
        store.createIndex('at', 'at');
      }
      if (!db.objectStoreNames.contains(STORE_CATALOG)) {
        db.createObjectStore(STORE_CATALOG);
      }
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error || new Error('IndexedDB open failed'));
  });
  return dbPromise;
}

export async function getCachedThumbnail(key: string): Promise<Blob | null> {
  try {
    const db = await openDb();
    return await new Promise((resolve) => {
      const tx = db.transaction(STORE_THUMBS, 'readonly');
      const req = tx.objectStore(STORE_THUMBS).get(key);
      req.onsuccess = () => {
        const val = req.result;
        if (val instanceof Blob) return resolve(val);
        if (val?.blob instanceof Blob) return resolve(val.blob);
        return resolve(null);
      };
      req.onerror = () => resolve(null);
    });
  } catch {
    return null;
  }
}

export async function putCachedThumbnail(key: string, blob: Blob): Promise<void> {
  try {
    const db = await openDb();
    await new Promise<void>((resolve) => {
      const tx = db.transaction(STORE_THUMBS, 'readwrite');
      const store = tx.objectStore(STORE_THUMBS);
      store.put({ blob, at: Date.now() }, key);
      const countReq = store.count();
      countReq.onsuccess = () => {
        if (countReq.result > MAX_THUMB_ENTRIES) {
          const curReq = store.openCursor();
          let toDelete = countReq.result - MAX_THUMB_ENTRIES;
          curReq.onsuccess = () => {
            const cur = curReq.result;
            if (cur && toDelete > 0) {
              cur.delete();
              toDelete--;
              cur.continue();
            }
          };
        }
      };
      tx.oncomplete = () => resolve();
      tx.onerror = () => resolve();
    });
  } catch {
    // non-fatal cache failure
  }
}

export async function putCachedThumbnailsBatch(
  entries: Array<{ key: string; blob: Blob }>
): Promise<void> {
  if (!entries || entries.length === 0) return;
  try {
    const db = await openDb();
    await new Promise<void>((resolve) => {
      const tx = db.transaction(STORE_THUMBS, 'readwrite');
      const store = tx.objectStore(STORE_THUMBS);
      const now = Date.now();
      for (const item of entries) {
        if (!item?.key || !item?.blob) continue;
        store.put({ blob: item.blob, at: now }, item.key);
      }
      const countReq = store.count();
      countReq.onsuccess = () => {
        if (countReq.result > MAX_THUMB_ENTRIES) {
          const curReq = store.openCursor();
          let toDelete = countReq.result - MAX_THUMB_ENTRIES;
          curReq.onsuccess = () => {
            const cur = curReq.result;
            if (cur && toDelete > 0) {
              cur.delete();
              toDelete--;
              cur.continue();
            }
          };
        }
      };
      tx.oncomplete = () => resolve();
      tx.onerror = () => resolve();
    });
  } catch {
    // non-fatal batch cache failure
  }
}

export async function deleteCachedThumbnail(key: string): Promise<void> {
  try {
    const db = await openDb();
    await new Promise<void>((resolve) => {
      const tx = db.transaction(STORE_THUMBS, 'readwrite');
      tx.objectStore(STORE_THUMBS).delete(key);
      tx.oncomplete = () => resolve();
      tx.onerror = () => resolve();
    });
  } catch {
    // non-fatal cache failure
  }
}

export async function getCachedEncryptedFile(key: string): Promise<Uint8Array | null> {
  try {
    const db = await openDb();
    return await new Promise((resolve) => {
      const tx = db.transaction(STORE_BLOBS, 'readonly');
      const req = tx.objectStore(STORE_BLOBS).get(key);
      req.onsuccess = () => {
        const val = req.result;
        resolve(val?.bytes instanceof Uint8Array ? val.bytes : null);
      };
      req.onerror = () => resolve(null);
    });
  } catch {
    return null;
  }
}

export async function deleteCachedEncryptedFile(key: string): Promise<void> {
  try {
    const db = await openDb();
    await new Promise<void>((resolve) => {
      const tx = db.transaction(STORE_BLOBS, 'readwrite');
      tx.objectStore(STORE_BLOBS).delete(key);
      tx.oncomplete = () => resolve();
      tx.onerror = () => resolve();
    });
  } catch {
    // non-fatal cache delete failure
  }
}

export async function putCachedEncryptedFile(key: string, bytes: Uint8Array): Promise<void> {
  if (bytes.byteLength > 64 * 1024 * 1024) return;
  try {
    const db = await openDb();
    await new Promise<void>((resolve) => {
      const tx = db.transaction(STORE_BLOBS, 'readwrite');
      const store = tx.objectStore(STORE_BLOBS);
      store.put({ key, bytes, at: Date.now() });
      const countReq = store.count();
      countReq.onsuccess = () => {
        if (countReq.result > MAX_BLOB_ENTRIES) {
          const idx = store.index('at');
          const curReq = idx.openCursor();
          curReq.onsuccess = () => {
            const cur = curReq.result;
            if (cur) cur.delete();
          };
        }
      };
      tx.oncomplete = () => resolve();
      tx.onerror = () => resolve();
    });
  } catch {
    // non-fatal cache failure
  }
}

export interface CatalogSnapshotRecord {
  items: FileEntry[];
  at: number;
  syncTsMs: number;
}

export async function getCachedCatalogSnapshotRecord(snapshotKey: string): Promise<CatalogSnapshotRecord | null> {
  try {
    const db = await openDb();
    return await new Promise((resolve) => {
      const tx = db.transaction(STORE_CATALOG, 'readonly');
      const req = tx.objectStore(STORE_CATALOG).get(snapshotKey);
      req.onsuccess = () => {
        const val = req.result;
        if (!Array.isArray(val?.items)) return resolve(null);
        resolve({
          items: val.items as FileEntry[],
          at: Number(val.at || 0),
          syncTsMs: Number(val.syncTsMs || val.at || 0),
        });
      };
      req.onerror = () => resolve(null);
    });
  } catch {
    return null;
  }
}

export async function getCachedCatalogSnapshot(snapshotKey: string): Promise<FileEntry[] | null> {
  const rec = await getCachedCatalogSnapshotRecord(snapshotKey);
  return rec ? rec.items : null;
}

export async function putCachedCatalogSnapshot(
  snapshotKey: string,
  items: FileEntry[],
  syncTsMs?: number
): Promise<void> {
  try {
    const db = await openDb();
    // Strip heavy temporary fields before persisting snapshot
    const slim = items.slice(0, 2000).map((it) => ({
      ...it,
      blurDataUrl: it.blurDataUrl && it.blurDataUrl.length <= 1024 ? it.blurDataUrl : undefined,
    }));
    await new Promise<void>((resolve) => {
      const now = Date.now();
      const tx = db.transaction(STORE_CATALOG, 'readwrite');
      tx.objectStore(STORE_CATALOG).put(
        { items: slim, at: now, syncTsMs: Number.isFinite(Number(syncTsMs)) && Number(syncTsMs) > 0 ? Number(syncTsMs) : now },
        snapshotKey
      );
      tx.oncomplete = () => resolve();
      tx.onerror = () => resolve();
    });
  } catch {
    // non-fatal snapshot failure
  }
}
