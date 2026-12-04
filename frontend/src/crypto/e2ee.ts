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

export async function deriveSubkey(vrk: Uint8Array, subkeyId: number, context8: string): Promise<Uint8Array> {
  const s = await getSodium();
  return s.crypto_kdf_derive_from_key(32, subkeyId, context8, vrk);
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
