import { getSodium } from '../../../crypto/e2ee';

export const DROP_CHUNK_PLAIN_SIZE = 1024 * 1024; // 1 MiB

function toB64Url(bytes: Uint8Array): string {
  let bin = '';
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function fromB64Url(str: string): Uint8Array {
  const pad = str.length % 4 === 0 ? '' : '='.repeat(4 - (str.length % 4));
  const b64 = str.replace(/-/g, '+').replace(/_/g, '/') + pad;
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

export async function generateDropDeviceKeyPair(): Promise<{ publicKeyB64: string; secretKeyB64: string }> {
  const sodium = await getSodium();
  const kp = sodium.crypto_box_keypair();
  return {
    publicKeyB64: toB64Url(kp.publicKey),
    secretKeyB64: toB64Url(kp.privateKey),
  };
}

export async function wrapDropTransferKey(
  transferId: string,
  receiverPublicKeyB64: string
): Promise<{ transferKey: Uint8Array; senderEphemeralPubB64: string; wrappedTransferKeyB64: string }> {
  const sodium = await getSodium();
  const transferKey = sodium.randombytes_buf(32);
  const eph = sodium.crypto_box_keypair();
  const recvPub = fromB64Url(receiverPublicKeyB64);
  const shared = sodium.crypto_box_beforenm(recvPub, eph.privateKey);
  const contextBytes = new Uint8Array(shared.length + eph.publicKey.length + recvPub.length);
  contextBytes.set(shared, 0);
  contextBytes.set(eph.publicKey, shared.length);
  contextBytes.set(recvPub, shared.length + eph.publicKey.length);
  const domain = new TextEncoder().encode('CLDR_TX1');
  const kek = sodium.crypto_generichash(32, contextBytes, domain);

  const nonce = sodium.randombytes_buf(sodium.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES);
  const ad = new TextEncoder().encode(`drop-key:${transferId}`);
  const ct = sodium.crypto_aead_xchacha20poly1305_ietf_encrypt(transferKey, ad, null, nonce, kek);
  const packed = new Uint8Array(nonce.length + ct.length);
  packed.set(nonce, 0);
  packed.set(ct, nonce.length);

  return {
    transferKey,
    senderEphemeralPubB64: toB64Url(eph.publicKey),
    wrappedTransferKeyB64: toB64Url(packed),
  };
}

export async function encryptDropFileToBlob(
  transferKey: Uint8Array,
  fileId: string,
  file: File
): Promise<{ cipherBlob: Blob; sha256Hex: string; cipherSize: number }> {
  const sodium = await getSodium();
  const parts: BlobPart[] = [];
  const plainBuf = await file.arrayBuffer();
  const plainBytes = new Uint8Array(plainBuf);
  const digestBuf = await crypto.subtle.digest('SHA-256', plainBytes);
  const sha256Hex = Array.from(new Uint8Array(digestBuf))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');

  let offset = 0;
  let chunkIdx = 0;
  let cipherSize = 0;
  while (offset < plainBytes.length || chunkIdx === 0) {
    const end = Math.min(plainBytes.length, offset + DROP_CHUNK_PLAIN_SIZE);
    const slice = plainBytes.subarray(offset, end);
    const nonce = sodium.randombytes_buf(sodium.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES);
    const ad = new TextEncoder().encode(`v2:drop_${fileId}:v1:${chunkIdx}`);
    const ct = sodium.crypto_aead_xchacha20poly1305_ietf_encrypt(slice, ad, null, nonce, transferKey);
    const frame = new Uint8Array(nonce.length + ct.length);
    frame.set(nonce, 0);
    frame.set(ct, nonce.length);
    parts.push(frame);
    cipherSize += frame.length;
    offset = end;
    chunkIdx += 1;
    if (offset >= plainBytes.length) break;
  }

  return {
    cipherBlob: new Blob(parts, { type: 'application/octet-stream' }),
    sha256Hex,
    cipherSize,
  };
}
