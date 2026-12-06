import { DeviceIdentity, generateDeviceIdentity, generateVaultRootKey, toB64, fromB64 } from './e2ee';

const DB_NAME = 'cloudora-e2ee-keystore';
const DB_VERSION = 1;
const STORE_KEYS = 'keys';

interface StoredVaultRecord {
  id: 'vault';
  iv: Uint8Array;
  ciphertext: Uint8Array;
  keyVersion: number;
}

interface StoredIdentityRecord {
  id: 'identity';
  iv: Uint8Array;
  ciphertext: Uint8Array;
}

function openDb(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const req = indexedDB.open(DB_NAME, DB_VERSION);
    req.onupgradeneeded = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains(STORE_KEYS)) {
        db.createObjectStore(STORE_KEYS, { keyPath: 'id' });
      }
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
}

function idbGet<T>(db: IDBDatabase, id: string): Promise<T | undefined> {
  return new Promise((resolve, reject) => {
    const tx = db.transaction(STORE_KEYS, 'readonly');
    const req = tx.objectStore(STORE_KEYS).get(id);
    req.onsuccess = () => resolve(req.result as T | undefined);
    req.onerror = () => reject(req.error);
  });
}

function idbPut(db: IDBDatabase, val: unknown): Promise<void> {
  return new Promise((resolve, reject) => {
    const tx = db.transaction(STORE_KEYS, 'readwrite');
    tx.objectStore(STORE_KEYS).put(val);
    tx.oncomplete = () => resolve();
    tx.onerror = () => reject(tx.error);
  });
}

function idbDelete(db: IDBDatabase, id: string): Promise<void> {
  return new Promise((resolve, reject) => {
    const tx = db.transaction(STORE_KEYS, 'readwrite');
    tx.objectStore(STORE_KEYS).delete(id);
    tx.oncomplete = () => resolve();
    tx.onerror = () => reject(tx.error);
  });
}

/**
 * Non-extractable Web Crypto AES-256-GCM key stored in IndexedDB.
 * Even if an attacker inspects IndexedDB bytes, the wrapping key material
 * cannot be exported via crypto.subtle.exportKey().
 */
async function getOrCreateWrappingKey(db: IDBDatabase): Promise<CryptoKey> {
  const existing = await idbGet<{ id: string; key: CryptoKey }>(db, 'wrapping_key');
  if (existing?.key) return existing.key;

  const key = await crypto.subtle.generateKey(
    { name: 'AES-GCM', length: 256 },
    false, // non-extractable!
    ['encrypt', 'decrypt']
  );
  await idbPut(db, { id: 'wrapping_key', key });
  return key;
}

async function sealBytes(wrappingKey: CryptoKey, plain: Uint8Array): Promise<{ iv: Uint8Array; ciphertext: Uint8Array }> {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const copy = new Uint8Array(plain);
  const ct = await crypto.subtle.encrypt({ name: 'AES-GCM', iv }, wrappingKey, copy.buffer);
  return { iv, ciphertext: new Uint8Array(ct) };
}

async function unsealBytes(wrappingKey: CryptoKey, iv: Uint8Array, ciphertext: Uint8Array): Promise<Uint8Array> {
  const ivCopy = new Uint8Array(iv);
  const ctCopy = new Uint8Array(ciphertext);
  const pt = await crypto.subtle.decrypt({ name: 'AES-GCM', iv: ivCopy }, wrappingKey, ctCopy.buffer);
  return new Uint8Array(pt);
}

export async function loadOrCreateDeviceIdentity(): Promise<DeviceIdentity> {
  const db = await openDb();
  const wrappingKey = await getOrCreateWrappingKey(db);
  const existing = await idbGet<StoredIdentityRecord>(db, 'identity');
  if (existing) {
    const pt = await unsealBytes(wrappingKey, existing.iv, existing.ciphertext);
    return JSON.parse(new TextDecoder().decode(pt)) as DeviceIdentity;
  }

  const identity = await generateDeviceIdentity();
  const sealed = await sealBytes(wrappingKey, new TextEncoder().encode(JSON.stringify(identity)));
  await idbPut(db, { id: 'identity', ...sealed } satisfies StoredIdentityRecord);
  return identity;
}

export async function saveVaultKeyLocally(vrk: Uint8Array, keyVersion: number): Promise<void> {
  const db = await openDb();
  const wrappingKey = await getOrCreateWrappingKey(db);
  const sealed = await sealBytes(wrappingKey, vrk);
  await idbPut(db, { id: 'vault', ...sealed, keyVersion } satisfies StoredVaultRecord);
}

export async function loadVaultKeyLocally(): Promise<{ vrk: Uint8Array; keyVersion: number } | null> {
  const db = await openDb();
  const wrappingKey = await getOrCreateWrappingKey(db);
  const rec = await idbGet<StoredVaultRecord>(db, 'vault');
  if (!rec) return null;
  const vrk = await unsealBytes(wrappingKey, rec.iv, rec.ciphertext);
  return { vrk, keyVersion: rec.keyVersion || 1 };
}

export async function clearVaultKeyLocally(): Promise<void> {
  const db = await openDb();
  await idbDelete(db, 'vault');
  await idbDelete(db, 'hierarchy');
}

export interface StoredVaultKeyEntry {
  vaultId: string;
  vaultType: string;
  activeVersion: number;
  versions: Record<number, string>; // keyVersion -> base64url(32-byte key)
}

export interface StoredHierarchyState {
  arkB64: string;
  arkVersion: number;
  vaults: Record<string, StoredVaultKeyEntry>; // vaultId -> entry
}

interface StoredHierarchyRecord {
  id: 'hierarchy';
  iv: Uint8Array;
  ciphertext: Uint8Array;
}

export async function saveHierarchyLocally(state: StoredHierarchyState): Promise<void> {
  const db = await openDb();
  const wrappingKey = await getOrCreateWrappingKey(db);
  const bytes = new TextEncoder().encode(JSON.stringify(state));
  const sealed = await sealBytes(wrappingKey, bytes);
  await idbPut(db, { id: 'hierarchy', ...sealed } satisfies StoredHierarchyRecord);
}

export async function loadHierarchyLocally(): Promise<StoredHierarchyState | null> {
  const db = await openDb();
  const wrappingKey = await getOrCreateWrappingKey(db);
  const rec = await idbGet<StoredHierarchyRecord>(db, 'hierarchy');
  if (!rec) return null;
  const pt = await unsealBytes(wrappingKey, rec.iv, rec.ciphertext);
  return JSON.parse(new TextDecoder().decode(pt)) as StoredHierarchyState;
}

export async function initializeNewVault(): Promise<{ vrk: Uint8Array; keyVersion: number; vrkB64: string }> {
  const vrk = await generateVaultRootKey();
  const keyVersion = 1;
  await saveVaultKeyLocally(vrk, keyVersion);
  return { vrk, keyVersion, vrkB64: toB64(vrk) };
}

export function decodeVrkB64(vrkB64: string): Uint8Array {
  return fromB64(vrkB64);
}
