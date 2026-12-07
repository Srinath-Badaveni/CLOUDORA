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
  await idbDelete(db, 'pending_master_packet');
}

export async function saveMasterLockLocally(masterLockJson: string): Promise<void> {
  const db = await openDb();
  const wrappingKey = await getOrCreateWrappingKey(db);
  const bytes = new TextEncoder().encode(masterLockJson);
  const sealed = await sealBytes(wrappingKey, bytes);
  await idbPut(db, { id: 'master_lock', ...sealed });
}

export async function loadMasterLockLocally(): Promise<string | null> {
  const db = await openDb();
  const wrappingKey = await getOrCreateWrappingKey(db);
  const rec = await idbGet<{ id: 'master_lock'; iv: Uint8Array; ciphertext: Uint8Array }>(db, 'master_lock');
  if (!rec) return null;
  const pt = await unsealBytes(wrappingKey, rec.iv, rec.ciphertext);
  return new TextDecoder().decode(pt);
}

export async function savePendingMasterPacket(packetJson: string): Promise<void> {
  const db = await openDb();
  const wrappingKey = await getOrCreateWrappingKey(db);
  const bytes = new TextEncoder().encode(packetJson);
  const sealed = await sealBytes(wrappingKey, bytes);
  await idbPut(db, { id: 'pending_master_packet', ...sealed });
}

export async function loadPendingMasterPacket(): Promise<string | null> {
  const db = await openDb();
  const wrappingKey = await getOrCreateWrappingKey(db);
  const rec = await idbGet<{ id: 'pending_master_packet'; iv: Uint8Array; ciphertext: Uint8Array }>(db, 'pending_master_packet');
  if (!rec) return null;
  const pt = await unsealBytes(wrappingKey, rec.iv, rec.ciphertext);
  return new TextDecoder().decode(pt);
}

export async function clearPendingMasterPacket(): Promise<void> {
  const db = await openDb();
  await idbDelete(db, 'pending_master_packet');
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

interface StoredRsaKeypairRecord {
  id: 'rsa_device_keypair';
  privateKey: CryptoKey;
  publicKey: CryptoKey;
  publicKeySpkiB64: string;
}

function bytesToStdB64(bytes: Uint8Array): string {
  let bin = '';
  for (let i = 0; i < bytes.length; i += 1) bin += String.fromCharCode(bytes[i]);
  return btoa(bin);
}

function stdB64ToBytes(b64: string): Uint8Array {
  const bin = atob(b64.trim());
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i += 1) out[i] = bin.charCodeAt(i);
  return out;
}

/**
 * Loads or generates a non-extractable RSA-OAEP-2048 (SHA-256) keypair inside IndexedDB
 * for top-level hardware/browser-bound cross-device ARK & VRK envelope wrapping.
 */
export async function loadOrCreateDeviceRsaKeypair(): Promise<StoredRsaKeypairRecord> {
  const db = await openDb();
  const existing = await idbGet<StoredRsaKeypairRecord>(db, 'rsa_device_keypair');
  if (existing?.privateKey && existing?.publicKey && existing?.publicKeySpkiB64) {
    return existing;
  }
  const kp = await crypto.subtle.generateKey(
    {
      name: 'RSA-OAEP',
      modulusLength: 2048,
      publicExponent: new Uint8Array([1, 0, 1]),
      hash: 'SHA-256',
    },
    false, // non-extractable private key!
    ['encrypt', 'decrypt']
  );
  const spki = await crypto.subtle.exportKey('spki', kp.publicKey);
  const rec: StoredRsaKeypairRecord = {
    id: 'rsa_device_keypair',
    privateKey: kp.privateKey,
    publicKey: kp.publicKey,
    publicKeySpkiB64: bytesToStdB64(new Uint8Array(spki)),
  };
  await idbPut(db, rec);
  return rec;
}

export async function rsaWrapHybridForDevice(
  rsaPublicKeySpkiB64: string,
  plaintextBytes: Uint8Array
): Promise<{ rsaWrappedKeyB64: string; payloadIvB64: string; payloadCipherB64: string }> {
  const ewkRaw = crypto.getRandomValues(new Uint8Array(32));
  try {
    const spkiBytes = stdB64ToBytes(rsaPublicKeySpkiB64);
    const pubKey = await crypto.subtle.importKey(
      'spki',
      spkiBytes.buffer as ArrayBuffer,
      { name: 'RSA-OAEP', hash: 'SHA-256' },
      false,
      ['encrypt']
    );
    const rsaWrappedBuf = await crypto.subtle.encrypt(
      { name: 'RSA-OAEP' },
      pubKey,
      ewkRaw.buffer as ArrayBuffer
    );
    const aesKey = await crypto.subtle.importKey(
      'raw',
      ewkRaw.buffer as ArrayBuffer,
      { name: 'AES-GCM' },
      false,
      ['encrypt']
    );
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const ptCopy = new Uint8Array(plaintextBytes);
    const ctBuf = await crypto.subtle.encrypt(
      { name: 'AES-GCM', iv },
      aesKey,
      ptCopy.buffer as ArrayBuffer
    );
    return {
      rsaWrappedKeyB64: bytesToStdB64(new Uint8Array(rsaWrappedBuf)),
      payloadIvB64: bytesToStdB64(iv),
      payloadCipherB64: bytesToStdB64(new Uint8Array(ctBuf)),
    };
  } finally {
    ewkRaw.fill(0);
  }
}

export async function rsaUnwrapHybridLocally(params: {
  rsaWrappedKeyB64: string;
  payloadIvB64: string;
  payloadCipherB64: string;
}): Promise<Uint8Array> {
  const kp = await loadOrCreateDeviceRsaKeypair();
  const rsaBytes = stdB64ToBytes(params.rsaWrappedKeyB64);
  const ewkRaw = new Uint8Array(
    await crypto.subtle.decrypt(
      { name: 'RSA-OAEP' },
      kp.privateKey,
      rsaBytes.buffer as ArrayBuffer
    )
  );
  try {
    const aesKey = await crypto.subtle.importKey(
      'raw',
      ewkRaw.buffer as ArrayBuffer,
      { name: 'AES-GCM' },
      false,
      ['decrypt']
    );
    const iv = stdB64ToBytes(params.payloadIvB64);
    const ct = stdB64ToBytes(params.payloadCipherB64);
    const pt = await crypto.subtle.decrypt(
      { name: 'AES-GCM', iv: iv.buffer as ArrayBuffer },
      aesKey,
      ct.buffer as ArrayBuffer
    );
    return new Uint8Array(pt);
  } finally {
    ewkRaw.fill(0);
  }
}
