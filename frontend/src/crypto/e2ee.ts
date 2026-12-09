import sodium from 'libsodium-wrappers-sumo';

let readyPromise: Promise<typeof sodium> | null = null;

export async function getSodium(): Promise<typeof sodium> {
  if (!readyPromise) {
    readyPromise = sodium.ready.then(() => sodium);
  }
  return readyPromise;
}

export const E2EE_VERSION = 'e2ee-v1';
export const E2EE_VERSION_V2 = 'e2ee-v2';
export const E2EE_VERSION_V3 = 'e2ee-v3';
export const PLAIN_CHUNK_SIZE = 4 * 1024 * 1024; // 4 MiB plaintext chunks
export const SECRETSTREAM_ABYTES = 17; // crypto_secretstream_xchacha20poly1305_ABYTES
export const SECRETSTREAM_HEADERBYTES = 24; // crypto_secretstream_xchacha20poly1305_HEADERBYTES
export const V2_PLAIN_CHUNK_SIZE = 1024 * 1024; // 1 MiB independent chunks
export const V2_OVERHEAD_BYTES = 24 + 16; // XChaCha20-Poly1305 nonce + tag
export const V2_CIPHER_CHUNK_SIZE = V2_PLAIN_CHUNK_SIZE + V2_OVERHEAD_BYTES;

export interface DeviceIdentity {
  deviceId: string;
  boxPublicKey: string; // base64url
  boxSecretKey: string; // base64url (never leaves device)
  signPublicKey: string; // base64url
  signSecretKey: string; // base64url (never leaves device)
  fingerprint: string;
}

export interface EncryptedDeviceEnvelope {
  targetDeviceId: string;
  senderDeviceId: string;
  keyVersion: number;
  nonce: string; // base64url
  ciphertext: string; // base64url
  signature: string; // base64url Ed25519 signature by sender
}

export interface FileMetadataPlain {
  name: string;
  relativePath: string;
  parentPath: string;
  mimeCategory: string;
  size: number;
  modifiedAt: string;
  takenAt?: string;
  uploadedAt?: string;
  width?: number;
  height?: number;
  durationMs?: number;
  cameraMake?: string;
  cameraModel?: string;
  gpsLat?: number;
  gpsLon?: number;
  locationLabel?: string;
  blurDataUrl?: string;
  isScreenshot?: boolean;
}

export function toB64(bytes: Uint8Array): string {
  return btoa(String.fromCharCode(...bytes))
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/g, '');
}

export function fromB64(str: string): Uint8Array {
  const pad = str.length % 4 === 0 ? '' : '='.repeat(4 - (str.length % 4));
  const b64 = str.replace(/-/g, '+').replace(/_/g, '/') + pad;
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

export async function computeFingerprint(signPub: Uint8Array, boxPub: Uint8Array): Promise<string> {
  const s = await getSodium();
  const combined = new Uint8Array(signPub.length + boxPub.length);
  combined.set(signPub, 0);
  combined.set(boxPub, signPub.length);
  const hash = s.crypto_generichash(32, combined, null);
  const hex = s.to_hex(hash).toUpperCase();
  // Format as 8 groups of 4 hex chars (128-bit display safety number)
  return hex.slice(0, 32).match(/.{1,4}/g)?.join('-') || hex.slice(0, 32);
}

export async function generateDeviceIdentity(existingDeviceId?: string): Promise<DeviceIdentity> {
  const s = await getSodium();
  const boxKp = s.crypto_box_keypair();
  const signKp = s.crypto_sign_keypair();
  const fingerprint = await computeFingerprint(signKp.publicKey, boxKp.publicKey);
  const deviceId =
    existingDeviceId || `web-${s.to_hex(s.randombytes_buf(8))}`;
  return {
    deviceId,
    boxPublicKey: toB64(boxKp.publicKey),
    boxSecretKey: toB64(boxKp.privateKey),
    signPublicKey: toB64(signKp.publicKey),
    signSecretKey: toB64(signKp.privateKey),
    fingerprint,
  };
}

export async function generateVaultRootKey(): Promise<Uint8Array> {
  const s = await getSodium();
  return s.randombytes_buf(32);
}

export async function generateFileKey(): Promise<Uint8Array> {
  const s = await getSodium();
  return s.crypto_secretstream_xchacha20poly1305_keygen();
}

const derivedSubkeyCache = new WeakMap<Uint8Array, Map<string, Promise<Uint8Array>>>();

export async function deriveSubkey(vrk: Uint8Array, subkeyId: number, context8: string): Promise<Uint8Array> {
  let keyMap = derivedSubkeyCache.get(vrk);
  if (!keyMap) {
    keyMap = new Map();
    derivedSubkeyCache.set(vrk, keyMap);
  }
  const cacheId = `${subkeyId}:${context8}`;
  const existing = keyMap.get(cacheId);
  if (existing) return existing;

  const promise = (async () => {
    const s = await getSodium();
    return s.crypto_kdf_derive_from_key(32, subkeyId, context8, vrk);
  })().catch((err) => {
    keyMap?.delete(cacheId);
    throw err;
  });
  keyMap.set(cacheId, promise);
  return promise;
}

export async function computeBlindIndex(vrk: Uint8Array, normalizedPath: string): Promise<string> {
  const s = await getSodium();
  const indexKey = await deriveSubkey(vrk, 2, 'CLDRINDX');
  const msg = s.from_string(normalizedPath);
  const tag = s.crypto_generichash(32, msg, indexKey);
  return s.to_hex(tag);
}

export async function aeadEncrypt(key: Uint8Array, plaintext: Uint8Array, aad: string): Promise<string> {
  const s = await getSodium();
  const nonce = s.randombytes_buf(s.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES);
  const ct = s.crypto_aead_xchacha20poly1305_ietf_encrypt(
    plaintext,
    s.from_string(aad),
    null,
    nonce,
    key
  );
  const packed = new Uint8Array(nonce.length + ct.length);
  packed.set(nonce, 0);
  packed.set(ct, nonce.length);
  return toB64(packed);
}

export async function aeadDecrypt(key: Uint8Array, packedB64: string, aad: string): Promise<Uint8Array> {
  const s = await getSodium();
  const packed = fromB64(packedB64);
  const npub = s.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES;
  if (packed.length <= npub) {
    throw new Error('Ciphertext too short');
  }
  const nonce = packed.subarray(0, npub);
  const ct = packed.subarray(npub);
  return s.crypto_aead_xchacha20poly1305_ietf_decrypt(
    null,
    ct,
    s.from_string(aad),
    nonce,
    key
  );
}

export async function encryptMetadata(
  vrk: Uint8Array,
  meta: FileMetadataPlain,
  entryId: string
): Promise<string> {
  const s = await getSodium();
  const metaKey = await deriveSubkey(vrk, 1, 'CLDRMETA');
  return aeadEncrypt(metaKey, s.from_string(JSON.stringify(meta)), `meta:${entryId}`);
}

export async function decryptMetadata(
  vrk: Uint8Array,
  packedB64: string,
  entryId: string
): Promise<FileMetadataPlain> {
  const s = await getSodium();
  const metaKey = await deriveSubkey(vrk, 1, 'CLDRMETA');
  const pt = await aeadDecrypt(metaKey, packedB64, `meta:${entryId}`);
  return JSON.parse(s.to_string(pt)) as FileMetadataPlain;
}

export async function encryptThumbnail(
  vrk: Uint8Array,
  thumbBytes: Uint8Array,
  entryId: string
): Promise<string> {
  const thumbKey = await deriveSubkey(vrk, 3, 'CLDRTHMB');
  return aeadEncrypt(thumbKey, thumbBytes, `thumb:${entryId}`);
}

export async function decryptThumbnail(
  vrk: Uint8Array,
  packedB64: string,
  entryId: string
): Promise<Uint8Array> {
  const thumbKey = await deriveSubkey(vrk, 3, 'CLDRTHMB');
  return aeadDecrypt(thumbKey, packedB64, `thumb:${entryId}`);
}

export async function wrapFileKey(
  vrk: Uint8Array,
  fek: Uint8Array,
  fileId: string,
  keyVersion: number
): Promise<string> {
  const fekWrapKey = await deriveSubkey(vrk, 4, 'CLDRFEKW');
  return aeadEncrypt(fekWrapKey, fek, `fek:${fileId}:v${keyVersion}`);
}

export async function unwrapFileKey(
  vrk: Uint8Array,
  wrappedB64: string,
  fileId: string,
  keyVersion: number
): Promise<Uint8Array> {
  const fekWrapKey = await deriveSubkey(vrk, 4, 'CLDRFEKW');
  return aeadDecrypt(fekWrapKey, wrappedB64, `fek:${fileId}:v${keyVersion}`);
}

export async function createEncryptStream(fek: Uint8Array, fileId: string, keyVersion: number) {
  const s = await getSodium();
  const { state, header } = s.crypto_secretstream_xchacha20poly1305_init_push(fek);

  return {
    headerB64: toB64(header),
    headerBytes: header,
    encryptChunk(plainChunk: Uint8Array, chunkIndex: number, isFinal: boolean): Uint8Array {
      const ad = s.from_string(`chunk:${fileId}:v${keyVersion}:${chunkIndex}`);
      const tag = isFinal
        ? s.crypto_secretstream_xchacha20poly1305_TAG_FINAL
        : s.crypto_secretstream_xchacha20poly1305_TAG_MESSAGE;
      return s.crypto_secretstream_xchacha20poly1305_push(state, plainChunk, ad, tag);
    },
  };
}

export async function createDecryptStream(
  fek: Uint8Array,
  headerB64: string,
  fileId: string,
  keyVersion: number
) {
  const s = await getSodium();
  const header = fromB64(headerB64);
  if (header.length !== s.crypto_secretstream_xchacha20poly1305_HEADERBYTES) {
    throw new Error('Invalid secretstream header length');
  }
  const state = s.crypto_secretstream_xchacha20poly1305_init_pull(header, fek);
  let finalized = false;

  return {
    decryptChunk(cipherChunk: Uint8Array, chunkIndex: number): { plaintext: Uint8Array; isFinal: boolean } {
      if (finalized) {
        throw new Error('Trailing data after TAG_FINAL');
      }
      const ad = s.from_string(`chunk:${fileId}:v${keyVersion}:${chunkIndex}`);
      const res = s.crypto_secretstream_xchacha20poly1305_pull(state, cipherChunk, ad);
      if (!res) {
        throw new Error(`Authentication failed on chunk ${chunkIndex}`);
      }
      const isFinal = res.tag === s.crypto_secretstream_xchacha20poly1305_TAG_FINAL;
      if (isFinal) finalized = true;
      return { plaintext: res.message, isFinal };
    },
    isFinalized(): boolean {
      return finalized;
    },
  };
}

export async function wrapVaultKeyForDevice(
  vrk: Uint8Array,
  recipientBoxPubB64: string,
  senderIdentity: DeviceIdentity,
  targetDeviceId: string,
  keyVersion: number
): Promise<EncryptedDeviceEnvelope> {
  const s = await getSodium();
  const nonce = s.randombytes_buf(s.crypto_box_NONCEBYTES);
  const ct = s.crypto_box_easy(
    vrk,
    nonce,
    fromB64(recipientBoxPubB64),
    fromB64(senderIdentity.boxSecretKey)
  );
  const nonceB64 = toB64(nonce);
  const ctB64 = toB64(ct);
  const signPayload = s.from_string(
    `wrap:${targetDeviceId}:${senderIdentity.deviceId}:${keyVersion}:${recipientBoxPubB64}:${nonceB64}:${ctB64}`
  );
  const sig = s.crypto_sign_detached(signPayload, fromB64(senderIdentity.signSecretKey));
  return {
    targetDeviceId,
    senderDeviceId: senderIdentity.deviceId,
    keyVersion,
    nonce: nonceB64,
    ciphertext: ctB64,
    signature: toB64(sig),
  };
}

export async function unwrapVaultKeyFromDevice(
  envelope: EncryptedDeviceEnvelope,
  recipientIdentity: DeviceIdentity,
  senderBoxPubB64: string,
  senderSignPubB64: string
): Promise<Uint8Array> {
  const s = await getSodium();
  const signPayload = s.from_string(
    `wrap:${envelope.targetDeviceId}:${envelope.senderDeviceId}:${envelope.keyVersion}:${recipientIdentity.boxPublicKey}:${envelope.nonce}:${envelope.ciphertext}`
  );
  const valid = s.crypto_sign_verify_detached(
    fromB64(envelope.signature),
    signPayload,
    fromB64(senderSignPubB64)
  );
  if (!valid) {
    throw new Error('Invalid sender signature on key envelope');
  }
  return s.crypto_box_open_easy(
    fromB64(envelope.ciphertext),
    fromB64(envelope.nonce),
    fromB64(senderBoxPubB64),
    fromB64(recipientIdentity.boxSecretKey)
  );
}

export async function derivePassphraseKey(passphrase: string, saltB64?: string): Promise<{ key: Uint8Array; saltB64: string }> {
  const s = await getSodium();
  const salt = saltB64 ? fromB64(saltB64) : s.randombytes_buf(s.crypto_pwhash_SALTBYTES);
  const key = s.crypto_pwhash(
    32,
    passphrase,
    salt,
    s.crypto_pwhash_OPSLIMIT_INTERACTIVE,
    s.crypto_pwhash_MEMLIMIT_INTERACTIVE,
    s.crypto_pwhash_ALG_ARGON2ID13
  );
  return { key, saltB64: toB64(salt) };
}

export async function createRecoveryEnvelope(vrk: Uint8Array, recoveryPassphrase: string): Promise<{
  recoveryKeyDisplay: string;
  saltB64: string;
  wrappedVrk: string;
}> {
  const s = await getSodium();
  const { key, saltB64 } = await derivePassphraseKey(recoveryPassphrase);
  const wrappedVrk = await aeadEncrypt(key, vrk, `recovery:${saltB64}`);
  return {
    recoveryKeyDisplay: recoveryPassphrase,
    saltB64,
    wrappedVrk,
  };
}

export async function unlockRecoveryEnvelope(
  wrappedVrk: string,
  saltB64: string,
  recoveryPassphrase: string
): Promise<Uint8Array> {
  const { key } = await derivePassphraseKey(recoveryPassphrase, saltB64);
  return aeadDecrypt(key, wrappedVrk, `recovery:${saltB64}`);
}

export async function generateRecoveryPhrase(): Promise<string> {
  const s = await getSodium();
  const bytes = s.randombytes_buf(24);
  const hex = s.to_hex(bytes).toUpperCase();
  return hex.match(/.{1,6}/g)?.join('-') || hex;
}

export async function createZeroKnowledgeShare(
  fek: Uint8Array,
  meta: { name: string; mimeCategory: string; size: number },
  streamHeaderB64: string,
  fileId: string,
  keyVersion: number,
  passcode?: string
): Promise<{
  shareSecretB64: string;
  kdfSalt: string | null;
  wrappedShareFek: string;
  encryptedShareMeta: string;
  authVerifier: string;
}> {
  const s = await getSodium();
  let shareKey: Uint8Array;
  let shareSecretB64: string;
  let kdfSalt: string | null = null;

  if (passcode && passcode.trim().length > 0) {
    const derived = await derivePassphraseKey(passcode.trim());
    shareKey = derived.key;
    kdfSalt = derived.saltB64;
    shareSecretB64 = '';
  } else {
    shareKey = s.randombytes_buf(32);
    shareSecretB64 = toB64(shareKey);
  }

  const wrappedShareFek = await aeadEncrypt(
    shareKey,
    fek,
    `share-fek:${fileId}:v${keyVersion}`
  );
  const encryptedShareMeta = await aeadEncrypt(
    shareKey,
    s.from_string(JSON.stringify({ ...meta, streamHeaderB64, fileId, keyVersion })),
    `share-meta:${fileId}`
  );
  // Auth verifier is a one-way hash of a derived auth token so server can verify passcode without ever knowing shareKey
  const authToken = s.crypto_generichash(32, s.from_string('share-auth'), shareKey);
  const authVerifier = s.to_hex(s.crypto_generichash(32, authToken, null));

  return {
    shareSecretB64,
    kdfSalt,
    wrappedShareFek,
    encryptedShareMeta,
    authVerifier,
  };
}

export async function encryptV2Chunk(
  fek: Uint8Array,
  fileId: string,
  keyVersion: number,
  chunkIndex: number,
  plain: Uint8Array
): Promise<Uint8Array> {
  const s = await getSodium();
  const npub = s.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES;
  const nonce = s.randombytes_buf(npub);
  const aad = s.from_string(`v2:${fileId}:v${keyVersion}:${chunkIndex}`);
  const ct = s.crypto_aead_xchacha20poly1305_ietf_encrypt(plain, aad, null, nonce, fek);
  const packed = new Uint8Array(nonce.length + ct.length);
  packed.set(nonce, 0);
  packed.set(ct, nonce.length);
  return packed;
}

export async function decryptV2Chunk(
  fek: Uint8Array,
  fileId: string,
  keyVersion: number,
  chunkIndex: number,
  cipherChunk: Uint8Array
): Promise<Uint8Array> {
  const s = await getSodium();
  const npub = s.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES;
  if (cipherChunk.length <= V2_OVERHEAD_BYTES) {
    throw new Error(`INVALID_FRAME_LENGTH: v2 chunk ${chunkIndex} too short (${cipherChunk.length})`);
  }
  const nonce = cipherChunk.subarray(0, npub);
  const ct = cipherChunk.subarray(npub);
  const aad = s.from_string(`v2:${fileId}:v${keyVersion}:${chunkIndex}`);
  return s.crypto_aead_xchacha20poly1305_ietf_decrypt(null, ct, aad, nonce, fek);
}

/**
 * Ephemeral X25519 + XChaCha20-Poly1305 Transit E2EE helpers matching `LocalVaultCrypto.kt`
 * for zero-knowledge Range streaming over `/api/transfers/range`.
 */
export async function generateTransitBoxKeyPair(): Promise<{
  publicKey: Uint8Array;
  privateKey: Uint8Array;
  publicKeyB64: string;
}> {
  const s = await getSodium();
  const kp = s.crypto_box_keypair();
  return {
    publicKey: kp.publicKey,
    privateKey: kp.privateKey,
    publicKeyB64: toB64(kp.publicKey),
  };
}

export async function deriveTransitKey(
  clientPriv: Uint8Array,
  clientPub: Uint8Array,
  agentPubB64: string
): Promise<Uint8Array> {
  const s = await getSodium();
  const agentPub = fromB64(agentPubB64);
  if (agentPub.length !== s.crypto_box_PUBLICKEYBYTES) {
    throw new Error('Invalid agent transit public key');
  }
  const shared = s.crypto_box_beforenm(agentPub, clientPriv);
  const ctx = new Uint8Array(shared.length + clientPub.length + agentPub.length);
  ctx.set(shared, 0);
  ctx.set(clientPub, shared.length);
  ctx.set(agentPub, shared.length + clientPub.length);
  zeroizeBytes(shared);
  try {
    return s.crypto_generichash(32, ctx, s.from_string('CLDR_TX1'));
  } finally {
    zeroizeBytes(ctx);
  }
}

export async function sealKeyPayloadForAgent(params: {
  transitKey: Uint8Array;
  fek: Uint8Array;
  streamHeader: string;
  fileId: string;
  keyVersion: number;
}): Promise<string> {
  const payload = JSON.stringify({
    fekB64: toB64(params.fek),
    streamHeader: params.streamHeader || '',
    keyVersion: params.keyVersion || 1,
  });
  const s = await getSodium();
  return aeadEncrypt(params.transitKey, s.from_string(payload), `seal:${params.fileId}`);
}

export async function decryptTransitChunk(
  transitKey: Uint8Array,
  packed: Uint8Array,
  aad: string
): Promise<Uint8Array> {
  const s = await getSodium();
  const npub = s.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES;
  if (packed.length <= npub + s.crypto_aead_xchacha20poly1305_ietf_ABYTES) {
    throw new Error('INVALID_TRANSIT_FRAME: chunk too short');
  }
  const nonce = packed.subarray(0, npub);
  const ct = packed.subarray(npub);
  return s.crypto_aead_xchacha20poly1305_ietf_decrypt(null, ct, s.from_string(aad), nonce, transitKey);
}

// ---------------------------------------------------------------------------
// Cloudora V3 Hierarchical Key Architecture (ARK -> Category Vault Keys -> FEK)
// ---------------------------------------------------------------------------

export type DefaultVaultCategory = 'photos' | 'videos' | 'documents' | 'other';

export const DEFAULT_VAULT_CATEGORIES: DefaultVaultCategory[] = [
  'photos',
  'videos',
  'documents',
  'other',
];

export function categoryToVaultType(mimeCategory: string): DefaultVaultCategory {
  const c = String(mimeCategory || '').toLowerCase();
  if (c === 'image' || c === 'photo' || c === 'photos') return 'photos';
  if (c === 'video' || c === 'videos') return 'videos';
  if (c === 'pdf' || c === 'text' || c === 'document' || c === 'documents') return 'documents';
  return 'other';
}

export function defaultVaultIdForType(vaultType: string): string {
  return `vault_${vaultType}`;
}

/**
 * Generates an independent cryptographically random 256-bit (32-byte) key via libsodium CSPRNG.
 */
export async function generateRandomKey256(): Promise<Uint8Array> {
  const s = await getSodium();
  return s.randombytes_buf(32);
}

/**
 * Best-effort clearing of sensitive key buffers in JS typed arrays.
 * Limitation: JavaScript engines with generational/copying GCs cannot guarantee all prior
 * heap copies (e.g. Base64 intermediates or JIT copies) are scrubbed before GC collection.
 */
export function zeroizeBytes(buf: Uint8Array | null | undefined): void {
  if (buf && buf.length > 0) {
    buf.fill(0);
  }
}

export interface KeyWrapAadParams {
  userId: string;
  vaultId: string;
  fileId: string;
  keyVersion: number;
  encryptionVersion: string;
  purpose: 'vault-wrap' | 'fek-wrap' | 'device-ark-wrap' | 'ark-recovery-secret' | 'ark-recovery-password' | 'master-rsa-priv';
}

export function buildKeyWrapAad(params: KeyWrapAadParams): string {
  return [
    'v3',
    params.purpose,
    `u:${params.userId}`,
    `v:${params.vaultId}`,
    `f:${params.fileId}`,
    `kv:${params.keyVersion}`,
    `fmt:${params.encryptionVersion}`,
  ].join('|');
}

export async function aeadWrapWithNonce(
  wrappingKey: Uint8Array,
  plaintextKey: Uint8Array,
  aad: string
): Promise<{ wrappedKeyB64: string; nonceB64: string }> {
  const s = await getSodium();
  const nonce = s.randombytes_buf(s.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES);
  const ct = s.crypto_aead_xchacha20poly1305_ietf_encrypt(
    plaintextKey,
    s.from_string(aad),
    null,
    nonce,
    wrappingKey
  );
  return {
    wrappedKeyB64: toB64(ct),
    nonceB64: toB64(nonce),
  };
}

export async function aeadUnwrapWithNonce(
  wrappingKey: Uint8Array,
  wrappedKeyB64: string,
  nonceB64: string,
  aad: string
): Promise<Uint8Array> {
  const s = await getSodium();
  const nonce = fromB64(nonceB64);
  const ct = fromB64(wrappedKeyB64);
  if (nonce.length !== s.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES) {
    throw new Error('Invalid key-wrap nonce length');
  }
  return s.crypto_aead_xchacha20poly1305_ietf_decrypt(
    null,
    ct,
    s.from_string(aad),
    nonce,
    wrappingKey
  );
}

export async function wrapVaultKeyWithArk(params: {
  ark: Uint8Array;
  vaultKey: Uint8Array;
  userId: string;
  vaultId: string;
  keyVersion: number;
}): Promise<{ wrappedVaultKey: string; wrappingNonce: string }> {
  const aad = buildKeyWrapAad({
    userId: params.userId,
    vaultId: params.vaultId,
    fileId: params.vaultId,
    keyVersion: params.keyVersion,
    encryptionVersion: E2EE_VERSION_V3,
    purpose: 'vault-wrap',
  });
  const { wrappedKeyB64, nonceB64 } = await aeadWrapWithNonce(params.ark, params.vaultKey, aad);
  return { wrappedVaultKey: wrappedKeyB64, wrappingNonce: nonceB64 };
}

export async function unwrapVaultKeyWithArk(params: {
  ark: Uint8Array;
  wrappedVaultKey: string;
  wrappingNonce: string;
  userId: string;
  vaultId: string;
  keyVersion: number;
}): Promise<Uint8Array> {
  const aad = buildKeyWrapAad({
    userId: params.userId,
    vaultId: params.vaultId,
    fileId: params.vaultId,
    keyVersion: params.keyVersion,
    encryptionVersion: E2EE_VERSION_V3,
    purpose: 'vault-wrap',
  });
  return aeadUnwrapWithNonce(params.ark, params.wrappedVaultKey, params.wrappingNonce, aad);
}

export async function wrapFekWithVaultKey(params: {
  vaultKey: Uint8Array;
  fek: Uint8Array;
  userId: string;
  vaultId: string;
  fileId: string;
  keyVersion: number;
  encryptionVersion?: string;
}): Promise<{ wrappedFileKey: string; keyWrapNonce: string }> {
  const fmt = params.encryptionVersion || E2EE_VERSION_V3;
  const aad = buildKeyWrapAad({
    userId: params.userId,
    vaultId: params.vaultId,
    fileId: params.fileId,
    keyVersion: params.keyVersion,
    encryptionVersion: fmt,
    purpose: 'fek-wrap',
  });
  const { wrappedKeyB64, nonceB64 } = await aeadWrapWithNonce(params.vaultKey, params.fek, aad);
  return { wrappedFileKey: wrappedKeyB64, keyWrapNonce: nonceB64 };
}

export async function unwrapFekWithVaultKey(params: {
  vaultKey: Uint8Array;
  wrappedFileKey: string;
  keyWrapNonce: string;
  userId: string;
  vaultId: string;
  fileId: string;
  keyVersion: number;
  encryptionVersion?: string;
}): Promise<Uint8Array> {
  const fmt = params.encryptionVersion || E2EE_VERSION_V3;
  const aad = buildKeyWrapAad({
    userId: params.userId,
    vaultId: params.vaultId,
    fileId: params.fileId,
    keyVersion: params.keyVersion,
    encryptionVersion: fmt,
    purpose: 'fek-wrap',
  });
  return aeadUnwrapWithNonce(params.vaultKey, params.wrappedFileKey, params.keyWrapNonce, aad);
}

export async function generateRecoverySecret256(): Promise<{ secretBytes: Uint8Array; secretDisplay: string }> {
  const s = await getSodium();
  const secretBytes = s.randombytes_buf(32);
  const b64 = toB64(secretBytes);
  return { secretBytes, secretDisplay: b64 };
}

export async function createArkRecoverySecretBackup(params: {
  ark: Uint8Array;
  secretBytes: Uint8Array;
  userId: string;
  arkVersion: number;
}): Promise<{ encryptedArkBackup: string; recoveryNonce: string }> {
  const aad = buildKeyWrapAad({
    userId: params.userId,
    vaultId: 'account-root',
    fileId: 'ark',
    keyVersion: params.arkVersion,
    encryptionVersion: E2EE_VERSION_V3,
    purpose: 'ark-recovery-secret',
  });
  const { wrappedKeyB64, nonceB64 } = await aeadWrapWithNonce(params.secretBytes, params.ark, aad);
  return { encryptedArkBackup: wrappedKeyB64, recoveryNonce: nonceB64 };
}

export async function unlockArkWithRecoverySecret(params: {
  secretDisplayOrBytes: string | Uint8Array;
  encryptedArkBackup: string;
  recoveryNonce: string;
  userId: string;
  arkVersion: number;
}): Promise<Uint8Array> {
  const key =
    typeof params.secretDisplayOrBytes === 'string'
      ? fromB64(params.secretDisplayOrBytes.trim())
      : params.secretDisplayOrBytes;
  if (key.length !== 32) {
    throw new Error('Recovery secret must decode to 32 bytes (256-bit)');
  }
  const aad = buildKeyWrapAad({
    userId: params.userId,
    vaultId: 'account-root',
    fileId: 'ark',
    keyVersion: params.arkVersion,
    encryptionVersion: E2EE_VERSION_V3,
    purpose: 'ark-recovery-secret',
  });
  return aeadUnwrapWithNonce(key, params.encryptedArkBackup, params.recoveryNonce, aad);
}

export async function createArkPasswordBackup(params: {
  ark: Uint8Array;
  password: string;
  userId: string;
  arkVersion: number;
}): Promise<{
  encryptedArkBackup: string;
  recoveryNonce: string;
  recoverySalt: string;
  kdfParameters: { alg: 'argon2id13'; opsLimit: number; memLimit: number; saltBytes: number };
}> {
  const s = await getSodium();
  const opsLimit = s.crypto_pwhash_OPSLIMIT_INTERACTIVE;
  const memLimit = s.crypto_pwhash_MEMLIMIT_INTERACTIVE;
  const saltBytes = s.crypto_pwhash_SALTBYTES;
  const salt = s.randombytes_buf(saltBytes);
  const kdfKey = s.crypto_pwhash(32, params.password, salt, opsLimit, memLimit, s.crypto_pwhash_ALG_ARGON2ID13);
  try {
    const aad = buildKeyWrapAad({
      userId: params.userId,
      vaultId: `salt:${toB64(salt)}`,
      fileId: 'ark',
      keyVersion: params.arkVersion,
      encryptionVersion: E2EE_VERSION_V3,
      purpose: 'ark-recovery-password',
    });
    const { wrappedKeyB64, nonceB64 } = await aeadWrapWithNonce(kdfKey, params.ark, aad);
    return {
      encryptedArkBackup: wrappedKeyB64,
      recoveryNonce: nonceB64,
      recoverySalt: toB64(salt),
      kdfParameters: { alg: 'argon2id13', opsLimit, memLimit, saltBytes },
    };
  } finally {
    zeroizeBytes(kdfKey);
  }
}

export async function wrapV3SyncEnvelopeForDevice(
  payloadBytes: Uint8Array,
  recipientBoxPubB64: string,
  senderIdentity: DeviceIdentity,
  targetDeviceId: string,
  arkVersion: number
): Promise<string> {
  const s = await getSodium();
  const recipientPub = fromB64(recipientBoxPubB64);
  const senderPub = fromB64(senderIdentity.boxPublicKey);
  const shared = s.crypto_box_beforenm(recipientPub, fromB64(senderIdentity.boxSecretKey));
  const ctx = new Uint8Array(shared.length + recipientPub.length + senderPub.length);
  ctx.set(shared, 0);
  ctx.set(recipientPub, shared.length);
  ctx.set(senderPub, shared.length + recipientPub.length);
  zeroizeBytes(shared);
  const syncKey = s.crypto_generichash(32, ctx, s.from_string('CLDR_TX1'));
  zeroizeBytes(ctx);
  try {
    const aad = `v3-dev-env:${targetDeviceId}:${senderIdentity.deviceId}:${arkVersion}:${recipientBoxPubB64}:${senderIdentity.boxPublicKey}`;
    const cipherB64 = await aeadEncrypt(syncKey, payloadBytes, aad);
    return JSON.stringify({
      senderDeviceId: senderIdentity.deviceId,
      senderBoxPublicKey: senderIdentity.boxPublicKey,
      targetDeviceId,
      arkVersion,
      ciphertext: cipherB64,
    });
  } finally {
    zeroizeBytes(syncKey);
  }
}

export async function unwrapV3SyncEnvelopeFromDevice(
  envelopeJson: string,
  recipientIdentity: DeviceIdentity
): Promise<Uint8Array> {
  const s = await getSodium();
  const env = JSON.parse(envelopeJson) as {
    senderDeviceId: string;
    senderBoxPublicKey: string;
    targetDeviceId?: string;
    arkVersion?: number;
    ciphertext: string;
  };
  const myPub = fromB64(recipientIdentity.boxPublicKey);
  const senderPub = fromB64(env.senderBoxPublicKey);
  const shared = s.crypto_box_beforenm(senderPub, fromB64(recipientIdentity.boxSecretKey));
  const ctx = new Uint8Array(shared.length + myPub.length + senderPub.length);
  ctx.set(shared, 0);
  ctx.set(myPub, shared.length);
  ctx.set(senderPub, shared.length + myPub.length);
  zeroizeBytes(shared);
  const syncKey = s.crypto_generichash(32, ctx, s.from_string('CLDR_TX1'));
  zeroizeBytes(ctx);
  try {
    const aad = `v3-dev-env:${recipientIdentity.deviceId}:${env.senderDeviceId}:${env.arkVersion ?? 1}:${recipientIdentity.boxPublicKey}:${env.senderBoxPublicKey}`;
    return await aeadDecrypt(syncKey, env.ciphertext, aad);
  } finally {
    zeroizeBytes(syncKey);
  }
}

export async function unlockArkWithPassword(params: {
  password: string;
  encryptedArkBackup: string;
  recoveryNonce: string;
  recoverySalt: string;
  kdfParameters?: { opsLimit?: number; memLimit?: number } | null;
  userId: string;
  arkVersion: number;
}): Promise<Uint8Array> {
  const s = await getSodium();
  const salt = fromB64(params.recoverySalt);
  const opsLimit = params.kdfParameters?.opsLimit || s.crypto_pwhash_OPSLIMIT_INTERACTIVE;
  const memLimit = params.kdfParameters?.memLimit || s.crypto_pwhash_MEMLIMIT_INTERACTIVE;
  const kdfKey = s.crypto_pwhash(32, params.password, salt, opsLimit, memLimit, s.crypto_pwhash_ALG_ARGON2ID13);
  try {
    const aad = buildKeyWrapAad({
      userId: params.userId,
      vaultId: `salt:${params.recoverySalt}`,
      fileId: 'ark',
      keyVersion: params.arkVersion,
      encryptionVersion: E2EE_VERSION_V3,
      purpose: 'ark-recovery-password',
    });
    return aeadUnwrapWithNonce(kdfKey, params.encryptedArkBackup, params.recoveryNonce, aad);
  } finally {
    zeroizeBytes(kdfKey);
  }
}

export interface MasterLockBundle {
  masterRsaPublicKey: string;
  encryptedMasterRsaPriv: string;
  masterRsaPrivNonce: string;
  masterRsaPrivSalt: string;
  kdfParameters: { alg: 'argon2id13'; opsLimit: number; memLimit: number; saltBytes: number };
  masterEncryptedRoot: {
    rsaWrappedKeyB64: string;
    payloadIvB64: string;
    payloadCipherB64: string;
  };
  arkVersion: number;
  vrkVersion: number;
}

function bytesToStdB64Local(bytes: Uint8Array): string {
  let bin = '';
  for (let i = 0; i < bytes.length; i += 1) bin += String.fromCharCode(bytes[i]);
  return btoa(bin);
}

function stdB64ToBytesLocal(b64: string): Uint8Array {
  const bin = atob(b64.trim());
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i += 1) out[i] = bin.charCodeAt(i);
  return out;
}

/**
 * Generates an Account Master RSA-2048 (OAEP SHA-256) keypair, encrypts { ARK, VRK }
 * with RSA-2048 + AES-256-GCM hybrid, and encrypts the Master RSA-2048 private key
 * with Argon2id(longMasterPassword) + XChaCha20-Poly1305.
 */
export async function createMasterRsaLock(params: {
  masterPassword: string;
  userId: string;
  arkB64: string;
  arkVersion: number;
  vrkB64: string;
  vrkVersion: number;
}): Promise<MasterLockBundle> {
  if (params.masterPassword.trim().length < 12) {
    throw new Error('Long Master Password must be at least 12 characters');
  }
  const s = await getSodium();
  const kp = await crypto.subtle.generateKey(
    {
      name: 'RSA-OAEP',
      modulusLength: 2048,
      publicExponent: new Uint8Array([1, 0, 1]),
      hash: 'SHA-256',
    },
    true,
    ['encrypt', 'decrypt']
  );
  const spkiBytes = new Uint8Array(await crypto.subtle.exportKey('spki', kp.publicKey));
  const pkcs8Bytes = new Uint8Array(await crypto.subtle.exportKey('pkcs8', kp.privateKey));
  const masterRsaPublicKey = bytesToStdB64Local(spkiBytes);

  const ewkRaw = crypto.getRandomValues(new Uint8Array(32));
  const opsLimit = s.crypto_pwhash_OPSLIMIT_INTERACTIVE;
  const memLimit = s.crypto_pwhash_MEMLIMIT_INTERACTIVE;
  const saltBytes = s.crypto_pwhash_SALTBYTES;
  const salt = s.randombytes_buf(saltBytes);
  const saltB64 = toB64(salt);
  const kdfKey = s.crypto_pwhash(32, params.masterPassword, salt, opsLimit, memLimit, s.crypto_pwhash_ALG_ARGON2ID13);
  const rootBytes = new TextEncoder().encode(
    JSON.stringify({
      arkB64: params.arkB64,
      arkVersion: params.arkVersion,
      vrkB64: params.vrkB64,
      vrkVersion: params.vrkVersion,
    })
  );

  try {
    const rsaWrappedBuf = await crypto.subtle.encrypt(
      { name: 'RSA-OAEP' },
      kp.publicKey,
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
    const ctBuf = await crypto.subtle.encrypt(
      { name: 'AES-GCM', iv },
      aesKey,
      rootBytes.buffer as ArrayBuffer
    );

    const aad = buildKeyWrapAad({
      userId: params.userId,
      vaultId: `salt:${saltB64}`,
      fileId: 'master-rsa',
      keyVersion: params.arkVersion,
      encryptionVersion: E2EE_VERSION_V3,
      purpose: 'master-rsa-priv',
    });
    const { wrappedKeyB64, nonceB64 } = await aeadWrapWithNonce(kdfKey, pkcs8Bytes, aad);

    return {
      masterRsaPublicKey,
      encryptedMasterRsaPriv: wrappedKeyB64,
      masterRsaPrivNonce: nonceB64,
      masterRsaPrivSalt: saltB64,
      kdfParameters: { alg: 'argon2id13', opsLimit, memLimit, saltBytes },
      masterEncryptedRoot: {
        rsaWrappedKeyB64: bytesToStdB64Local(new Uint8Array(rsaWrappedBuf)),
        payloadIvB64: bytesToStdB64Local(iv),
        payloadCipherB64: bytesToStdB64Local(new Uint8Array(ctBuf)),
      },
      arkVersion: params.arkVersion,
      vrkVersion: params.vrkVersion,
    };
  } finally {
    zeroizeBytes(pkcs8Bytes);
    zeroizeBytes(ewkRaw);
    zeroizeBytes(kdfKey);
    zeroizeBytes(rootBytes);
  }
}

/**
 * Uses the user's Long Master Password -> Argon2id -> decrypts Master RSA-2048 Private Key
 * -> RSA-OAEP-2048 decrypts { ARK, VRK } in RAM.
 */
export async function unlockMasterRsaLock(params: {
  masterPassword: string;
  userId: string;
  masterLock: MasterLockBundle;
}): Promise<{ arkB64: string; arkVersion: number; vrkB64: string; vrkVersion: number }> {
  const s = await getSodium();
  const salt = fromB64(params.masterLock.masterRsaPrivSalt);
  const opsLimit = params.masterLock.kdfParameters?.opsLimit || s.crypto_pwhash_OPSLIMIT_INTERACTIVE;
  const memLimit = params.masterLock.kdfParameters?.memLimit || s.crypto_pwhash_MEMLIMIT_INTERACTIVE;
  const kdfKey = s.crypto_pwhash(32, params.masterPassword, salt, opsLimit, memLimit, s.crypto_pwhash_ALG_ARGON2ID13);
  let pkcs8Bytes: Uint8Array | null = null;
  let ewkRaw: Uint8Array | null = null;
  try {
    const aad = buildKeyWrapAad({
      userId: params.userId,
      vaultId: `salt:${params.masterLock.masterRsaPrivSalt}`,
      fileId: 'master-rsa',
      keyVersion: params.masterLock.arkVersion || 1,
      encryptionVersion: E2EE_VERSION_V3,
      purpose: 'master-rsa-priv',
    });
    pkcs8Bytes = await aeadUnwrapWithNonce(
      kdfKey,
      params.masterLock.encryptedMasterRsaPriv,
      params.masterLock.masterRsaPrivNonce,
      aad
    );
    const privKey = await crypto.subtle.importKey(
      'pkcs8',
      new Uint8Array(pkcs8Bytes).buffer as ArrayBuffer,
      { name: 'RSA-OAEP', hash: 'SHA-256' },
      false,
      ['decrypt']
    );
    const rsaBytes = stdB64ToBytesLocal(params.masterLock.masterEncryptedRoot.rsaWrappedKeyB64);
    ewkRaw = new Uint8Array(
      await crypto.subtle.decrypt(
        { name: 'RSA-OAEP' },
        privKey,
        rsaBytes.buffer as ArrayBuffer
      )
    );
    const aesKey = await crypto.subtle.importKey(
      'raw',
      new Uint8Array(ewkRaw).buffer as ArrayBuffer,
      { name: 'AES-GCM' },
      false,
      ['decrypt']
    );
    const iv = stdB64ToBytesLocal(params.masterLock.masterEncryptedRoot.payloadIvB64);
    const ct = stdB64ToBytesLocal(params.masterLock.masterEncryptedRoot.payloadCipherB64);
    const plainBytes = new Uint8Array(
      await crypto.subtle.decrypt(
        { name: 'AES-GCM', iv: iv.buffer as ArrayBuffer },
        aesKey,
        ct.buffer as ArrayBuffer
      )
    );
    try {
      return JSON.parse(new TextDecoder().decode(plainBytes)) as {
        arkB64: string;
        arkVersion: number;
        vrkB64: string;
        vrkVersion: number;
      };
    } finally {
      zeroizeBytes(plainBytes);
    }
  } finally {
    zeroizeBytes(kdfKey);
    zeroizeBytes(pkcs8Bytes);
    zeroizeBytes(ewkRaw);
  }
}
