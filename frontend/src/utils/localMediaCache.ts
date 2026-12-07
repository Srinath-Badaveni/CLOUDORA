const DB_NAME = 'cloudora-media-cache';
const STORE_THUMBS = 'thumbs';
const STORE_BLOBS = 'blobs';
const MAX_BLOB_ENTRIES = 120;

let dbPromise: Promise<IDBDatabase> | null = null;

function openDb(): Promise<IDBDatabase> {
  if (typeof indexedDB === 'undefined') {
    return Promise.reject(new Error('IndexedDB unavailable'));
  }
  if (dbPromise) return dbPromise;
  dbPromise = new Promise((resolve, reject) => {
    const req = indexedDB.open(DB_NAME, 1);
    req.onupgradeneeded = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains(STORE_THUMBS)) {
        db.createObjectStore(STORE_THUMBS);
      }
      if (!db.objectStoreNames.contains(STORE_BLOBS)) {
        const store = db.createObjectStore(STORE_BLOBS, { keyPath: 'key' });
        store.createIndex('at', 'at');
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
      req.onsuccess = () => resolve(req.result instanceof Blob ? req.result : null);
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
      tx.objectStore(STORE_THUMBS).put(blob, key);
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

export async function putCachedEncryptedFile(key: string, bytes: Uint8Array): Promise<void> {
  // Skip caching huge files (> 64 MiB) in IndexedDB to keep browser quota healthy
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
            if (cur) {
              store.delete(cur.primaryKey);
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
