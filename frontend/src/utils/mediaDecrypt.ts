import { apiFetch } from '../api/client';
import {
  createDecryptStream,
  decryptV2Chunk,
  E2EE_VERSION,
  E2EE_VERSION_V2,
  E2EE_VERSION_V3,
  PLAIN_CHUNK_SIZE,
  SECRETSTREAM_ABYTES,
  unwrapFekWithVaultKey,
  unwrapFileKey,
  V2_CIPHER_CHUNK_SIZE,
  V2_OVERHEAD_BYTES,
  V2_PLAIN_CHUNK_SIZE,
  zeroizeBytes,
} from '../crypto/e2ee';
import { FileEntry } from '../types';
import { downloadFromDriveDirect, triggerOnDemandDrivePull } from './googleDriveClient';
import { getCachedEncryptedFile, putCachedEncryptedFile } from './localMediaCache';
import { decodeHeadTailBundle, inferVideoMime } from './videoPreview';

export interface VaultKeyAccess {
  userId: string | null;
  getVaultKeyById: (vaultId: string, version?: number) => Uint8Array | null;
}

export function inferMediaMime(entry: FileEntry): string {
  const lower = (entry.name || '').toLowerCase();
  if (lower.endsWith('.png')) return 'image/png';
  if (lower.endsWith('.webp')) return 'image/webp';
  if (lower.endsWith('.gif')) return 'image/gif';
  if (lower.endsWith('.avif')) return 'image/avif';
  if (lower.endsWith('.heic') || lower.endsWith('.heif')) return 'image/heic';
  if (entry.mediaKind === 'video' || entry.mimeCategory === 'video' || /\.(mp4|mkv|webm|mov|m4v|3gp)$/.test(lower)) {
    return inferVideoMime(entry.name || 'video.mp4');
  }
  return 'image/jpeg';
}

async function resolveFekForEntry(
  entry: FileEntry,
  vrk: Uint8Array,
  vaultCtx: VaultKeyAccess,
  override?: {
    wrappedFek?: string;
    keyVersion?: number;
    vaultId?: string;
    keyWrapNonce?: string;
    vaultKeyVersion?: number;
    encryptionVersion?: string;
  }
): Promise<Uint8Array> {
  const wFek = override?.wrappedFek || entry.wrappedFek || '';
  const encVer = override?.encryptionVersion || entry.encryptionVersion || E2EE_VERSION;
  const vId = override?.vaultId || entry.vaultId || '';
  const wNonce = override?.keyWrapNonce || entry.keyWrapNonce || '';
  const kVer = override?.keyVersion || entry.keyVersion || 1;
  const vkVer = override?.vaultKeyVersion || entry.vaultKeyVersion || kVer;

  if (!wFek || !entry.entryId) throw new Error('Missing wrapped key envelope');

  if (vId && wNonce && vaultCtx.userId) {
    const unlockedKey = vaultCtx.getVaultKeyById(vId, vkVer);
    if (unlockedKey) {
      try {
        return await unwrapFekWithVaultKey({
          vaultKey: unlockedKey,
          wrappedFileKey: wFek,
          keyWrapNonce: wNonce,
          userId: vaultCtx.userId,
          vaultId: vId,
          fileId: entry.entryId,
          keyVersion: vkVer,
          encryptionVersion: encVer,
        });
      } finally {
        zeroizeBytes(unlockedKey);
      }
    }
  }
  return unwrapFileKey(vrk, wFek, entry.entryId, kVer);
}

export async function decryptEntryForViewer(
  entry: FileEntry,
  vrk: Uint8Array | null,
  vaultCtx: VaultKeyAccess,
  opts: { quality?: 'standard' | 'original'; mode?: '' | 'continue' } = {}
): Promise<{ blob: Blob; isPartialPreview: boolean }> {
  const deviceId = entry.deviceId || '';
  const volumeKey = entry.volumeKey || 'internal';
  const isVideo = entry.mediaKind === 'video' || entry.mimeCategory === 'video';
  const mime = inferMediaMime(entry);

  if (!entry.encryptionVersion || entry.encryptionVersion === 'legacy') {
    const qs = new URLSearchParams({
      deviceId,
      volumeKey,
      path: entry.relativePath,
    });
    const resp = await fetch(`/api/transfers/download?${qs.toString()}`, { credentials: 'include' });
    if (!resp.ok) throw new Error(`Download failed (${resp.status})`);
    return { blob: await resp.blob(), isPartialPreview: false };
  }

  if (!vrk || !entry.entryId) {
    throw new Error('Vault is locked — unlock your Master Password in Library → Settings.');
  }

  // Video cache fast stream-plan when standard quality is requested and cached video head+tail exists
  if (isVideo && entry.encryptionVersion === E2EE_VERSION_V2 && opts.quality !== 'original') {
    try {
      const planQs = new URLSearchParams({
        deviceId,
        volumeKey,
        fileId: entry.entryId,
        quality: opts.quality || 'standard',
        ...(opts.mode ? { mode: opts.mode } : {}),
      });
      const planResp = await fetch(`/api/transfers/video-cache/stream-plan?${planQs.toString()}`, {
        credentials: 'include',
      });
      if (planResp.ok) {
        const plan = (await planResp.json()) as {
          mode?: string;
          isPreview?: boolean;
          isPartialPreview?: boolean;
          wrappedFek?: string;
          keyVersion?: number;
          vaultKeyVersion?: number;
          keyWrapNonce?: string;
          vaultId?: string;
          encryptionVersion?: string;
          headTailUrl?: string;
          headTailAccessToken?: string;
          stageUrl?: string;
          directDeviceUrl?: string;
        };
        if (plan.headTailUrl) {
          const htHeaders: Record<string, string> = {};
          if (plan.headTailAccessToken) htHeaders.Authorization = `Bearer ${plan.headTailAccessToken}`;
          const htResp = await fetch(plan.headTailUrl, { headers: htHeaders });
          if (htResp.ok) {
            const htBytes = new Uint8Array(await htResp.arrayBuffer());
            const decoded = decodeHeadTailBundle(htBytes);
            const partsList = Array.from(decoded.entries()).map(([index, bytes]) => ({ index, bytes }));
            if (plan.stageUrl) {
              const stResp = await fetch(plan.stageUrl);
              if (stResp.ok) {
                const stMap = decodeHeadTailBundle(new Uint8Array(await stResp.arrayBuffer()));
                for (const [index, bytes] of stMap.entries()) partsList.push({ index, bytes });
              }
            } else if (plan.directDeviceUrl) {
              const dvResp = await fetch(plan.directDeviceUrl, { credentials: 'include' });
              if (dvResp.ok) {
                const dvMap = decodeHeadTailBundle(new Uint8Array(await dvResp.arrayBuffer()));
                for (const [index, bytes] of dvMap.entries()) partsList.push({ index, bytes });
              }
            }
            partsList.sort((a, b) => a.index - b.index);
            if (partsList.length > 0 && (plan.isPreview || plan.mode === 'preview_only' || !plan.stageUrl)) {
              const keyVer = plan.keyVersion || entry.keyVersion || 1;
              const fek = await resolveFekForEntry(entry, vrk, vaultCtx, plan);
              const fekId = plan.isPreview ? `prev_${entry.entryId}` : entry.entryId;
              const plainParts: BlobPart[] = [];
              try {
                for (const chunk of partsList) {
                  const pt = await decryptV2Chunk(fek, fekId, keyVer, chunk.index, chunk.bytes);
                  plainParts.push(new Uint8Array(pt));
                }
                return { blob: new Blob(plainParts, { type: mime }), isPartialPreview: Boolean(plan.isPartialPreview || plan.isPreview) };
              } finally {
                zeroizeBytes(fek);
              }
            }
          }
        }
      }
    } catch {
      // Fall through cleanly to resolve-source / cloud direct / agent
    }
  }

  // Ciphertext blob cache in IndexedDB (never plaintext!)
  const cacheKey = `${deviceId}:${volumeKey}:${entry.entryId}:${entry.integrityHash || entry.modifiedAt || ''}`;
  let cipherBytes = await getCachedEncryptedFile(cacheKey);
  let hdrEncVer = '';
  let hdrWrappedFek = '';
  let hdrKeyVer = 0;
  let hdrVaultId = '';
  let hdrWrapNonce = '';
  let hdrVaultKeyVer = 0;
  let hdrFrameSize = 0;
  let hdrStreamHeader = '';

  if (!cipherBytes) {
    const plan = await apiFetch<{
      mode: string;
      downloadUrl?: string;
      accessToken?: string;
      canStageToDrive?: boolean;
      wrappedFek?: string;
      keyVersion?: number;
      vaultKeyVersion?: number;
      keyWrapNonce?: string;
      vaultId?: string;
      frameSize?: number;
      streamHeader?: string;
      encryptionVersion?: string;
    }>('/api/transfers/resolve-source', {
      method: 'POST',
      body: JSON.stringify({ deviceId, volumeKey, fileId: entry.entryId }),
    }).catch(() => null);

    if (plan) {
      hdrEncVer = plan.encryptionVersion || '';
      hdrWrappedFek = plan.wrappedFek || '';
      hdrKeyVer = plan.keyVersion || 0;
      hdrVaultId = plan.vaultId || '';
      hdrWrapNonce = plan.keyWrapNonce || '';
      hdrVaultKeyVer = plan.vaultKeyVersion || 0;
      hdrFrameSize = plan.frameSize || 0;
      hdrStreamHeader = plan.streamHeader || '';
    }

    if (plan?.mode === 'gdrive_direct' && plan.downloadUrl && plan.accessToken) {
      cipherBytes = await downloadFromDriveDirect(plan.downloadUrl, plan.accessToken).catch(() => null);
    } else if (plan?.mode === 's3_direct' && plan.downloadUrl) {
      const s3Resp = await fetch(plan.downloadUrl).catch(() => null);
      if (s3Resp?.ok) cipherBytes = new Uint8Array(await s3Resp.arrayBuffer());
    } else if (plan?.mode === 'agent_online' && plan.canStageToDrive) {
      const ready = await triggerOnDemandDrivePull(deviceId, volumeKey, entry.entryId).catch(() => null);
      if (ready) cipherBytes = await downloadFromDriveDirect(ready.downloadUrl, ready.accessToken).catch(() => null);
    }

    if (!cipherBytes) {
      const qs = new URLSearchParams({ deviceId, volumeKey, fileId: entry.entryId });
      const resp = await fetch(`/api/transfers/download?${qs.toString()}`, { credentials: 'include' });
      if (!resp.ok) {
        const errJson = await resp.json().catch(() => ({}));
        throw new Error(errJson.error || `Download failed (${resp.status})`);
      }
      hdrEncVer = resp.headers.get('X-Cloudora-E2EE') || hdrEncVer;
      hdrWrappedFek = resp.headers.get('X-Cloudora-Wrapped-Fek') || hdrWrappedFek;
      hdrStreamHeader = resp.headers.get('X-Cloudora-Stream-Header') || hdrStreamHeader;
      hdrKeyVer = Number(resp.headers.get('X-Cloudora-Key-Version') || 0) || hdrKeyVer;
      hdrVaultId = resp.headers.get('X-Cloudora-Vault-Id') || hdrVaultId;
      hdrWrapNonce = resp.headers.get('X-Cloudora-Key-Wrap-Nonce') || hdrWrapNonce;
      hdrVaultKeyVer = Number(resp.headers.get('X-Cloudora-Vault-Key-Version') || 0) || hdrVaultKeyVer;
      hdrFrameSize = Number(resp.headers.get('X-Cloudora-Frame-Size') || 0) || hdrFrameSize;
      cipherBytes = new Uint8Array(await resp.arrayBuffer());
    }
    await putCachedEncryptedFile(cacheKey, cipherBytes);
  }

  const effEncVer = hdrEncVer || entry.encryptionVersion || E2EE_VERSION_V3;
  const effKeyVer = hdrKeyVer || entry.keyVersion || 1;
  const fek = await resolveFekForEntry(entry, vrk, vaultCtx, {
    wrappedFek: hdrWrappedFek,
    keyVersion: effKeyVer,
    vaultId: hdrVaultId,
    keyWrapNonce: hdrWrapNonce,
    vaultKeyVersion: hdrVaultKeyVer,
    encryptionVersion: effEncVer,
  });

  const plainParts: BlobPart[] = [];
  try {
    if (effEncVer === E2EE_VERSION_V2) {
      const chunkMax = (hdrFrameSize || entry.frameSize || V2_PLAIN_CHUNK_SIZE) + V2_OVERHEAD_BYTES;
      for (let off = 0, idx = 0; off < cipherBytes.length; off += chunkMax, idx++) {
        const slice = cipherBytes.subarray(off, Math.min(cipherBytes.length, off + chunkMax));
        const pt = await decryptV2Chunk(fek, entry.entryId, effKeyVer, idx, slice);
        plainParts.push(new Uint8Array(pt));
      }
    } else {
      const sHdr = hdrStreamHeader || entry.streamHeader || '';
      const framePlain = hdrFrameSize || entry.frameSize || PLAIN_CHUNK_SIZE;
      const chunkMax = framePlain + SECRETSTREAM_ABYTES;
      const stream = await createDecryptStream(fek, sHdr, entry.entryId, effKeyVer);
      for (let off = 0, idx = 0; off < cipherBytes.length; off += chunkMax, idx++) {
        const slice = cipherBytes.subarray(off, Math.min(cipherBytes.length, off + chunkMax));
        const { plaintext } = stream.decryptChunk(slice, idx);
        plainParts.push(new Uint8Array(plaintext));
      }
    }
    return { blob: new Blob(plainParts, { type: mime }), isPartialPreview: false };
  } finally {
    zeroizeBytes(fek);
  }
}
