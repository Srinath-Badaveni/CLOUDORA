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
  V2_OVERHEAD_BYTES,
  V2_PLAIN_CHUNK_SIZE,
  zeroizeBytes,
} from '../crypto/e2ee';
import { FileEntry } from '../types';
import { downloadFromDriveDirect, triggerOnDemandDrivePull } from './googleDriveClient';
import { deleteCachedEncryptedFile, getCachedEncryptedFile, putCachedEncryptedFile } from './localMediaCache';
import { decodeHeadTailBundle, inferVideoMime } from './videoPreview';

export interface VaultKeyAccess {
  userId: string | null;
  getVaultKeyById: (vaultId: string, version?: number) => Uint8Array | null;
}

export function inferMediaMime(entry: FileEntry): string {
  const lower = (entry.name || '').toLowerCase();
  if (lower.endsWith('.jpg') || lower.endsWith('.jpeg')) return 'image/jpeg';
  if (lower.endsWith('.png')) return 'image/png';
  if (lower.endsWith('.webp')) return 'image/webp';
  if (lower.endsWith('.gif')) return 'image/gif';
  if (lower.endsWith('.avif')) return 'image/avif';
  if (lower.endsWith('.bmp')) return 'image/bmp';
  if (lower.endsWith('.svg')) return 'image/svg+xml';
  if (lower.endsWith('.heic') || lower.endsWith('.heif')) return 'image/heic';
  if (lower.endsWith('.pdf') || entry.mimeCategory === 'pdf') return 'application/pdf';
  if (lower.endsWith('.json')) return 'application/json;charset=utf-8';
  if (lower.endsWith('.csv')) return 'text/csv;charset=utf-8';
  if (lower.endsWith('.html') || lower.endsWith('.htm')) return 'text/html;charset=utf-8';
  if (lower.endsWith('.xml')) return 'application/xml;charset=utf-8';
  if (/\.(txt|md|log|yaml|yml|ini|conf|sh|py|kt|java|sql|css|js|ts|tsx|jsx)$/.test(lower) || entry.mimeCategory === 'text') {
    return 'text/plain;charset=utf-8';
  }
  if (lower.endsWith('.doc')) return 'application/msword';
  if (lower.endsWith('.docx')) return 'application/vnd.openxmlformats-officedocument.wordprocessingml.document';
  if (lower.endsWith('.xls')) return 'application/vnd.ms-excel';
  if (lower.endsWith('.xlsx')) return 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet';
  if (lower.endsWith('.ppt')) return 'application/vnd.ms-powerpoint';
  if (lower.endsWith('.pptx')) return 'application/vnd.openxmlformats-officedocument.presentationml.presentation';
  if (lower.endsWith('.mp3')) return 'audio/mpeg';
  if (lower.endsWith('.m4a')) return 'audio/mp4';
  if (lower.endsWith('.wav')) return 'audio/wav';
  if (lower.endsWith('.ogg')) return 'audio/ogg';
  if (lower.endsWith('.flac')) return 'audio/flac';
  if (lower.endsWith('.aac')) return 'audio/aac';
  if (lower.endsWith('.zip')) return 'application/zip';
  if (entry.mediaKind === 'video' || entry.mimeCategory === 'video' || /\.(mp4|mkv|webm|mov|m4v|3gp|avi)$/.test(lower)) {
    return inferVideoMime(entry.name || 'video.mp4');
  }
  if (entry.mediaKind === 'photo' || entry.mimeCategory === 'image') return 'image/jpeg';
  return 'application/octet-stream';
}

interface KeyEnvelope {
  wrappedFek?: string;
  keyVersion?: number;
  vaultId?: string;
  keyWrapNonce?: string;
  vaultKeyVersion?: number;
  encryptionVersion?: string;
}

async function tryUnwrapEnvelope(
  entryId: string,
  vrk: Uint8Array,
  vaultCtx: VaultKeyAccess,
  env: KeyEnvelope
): Promise<{ fek: Uint8Array; lockedCompartment?: string; lastError?: unknown }> {
  const wFek = env.wrappedFek || '';
  if (!wFek) return { fek: new Uint8Array(0), lastError: new Error('Missing wrapped FEK') };

  const encVer = env.encryptionVersion || E2EE_VERSION;
  const vId = env.vaultId || '';
  const wNonce = env.keyWrapNonce || '';
  const kVer = env.keyVersion || 1;
  const vkVer = env.vaultKeyVersion || kVer;
  let lastError: unknown = null;
  let lockedCompartment: string | undefined;

  if (vId && wNonce && vaultCtx.userId) {
    const verCandidates = Array.from(new Set([vkVer, kVer, 1].filter((n) => Number.isFinite(n) && n > 0)));
    const primaryFmt = encVer || E2EE_VERSION_V3;
    const altFmt = primaryFmt === E2EE_VERSION_V3 ? E2EE_VERSION_V2 : E2EE_VERSION_V3;
    let hadAnyKey = false;

    for (const vTry of verCandidates) {
      const unlockedKey = vaultCtx.getVaultKeyById(vId, vTry) || vaultCtx.getVaultKeyById(vId);
      if (!unlockedKey) continue;
      hadAnyKey = true;
      try {
        for (const fmtTry of [primaryFmt, altFmt]) {
          for (const kvTry of verCandidates) {
            try {
              const fek = await unwrapFekWithVaultKey({
                vaultKey: unlockedKey,
                wrappedFileKey: wFek,
                keyWrapNonce: wNonce,
                userId: vaultCtx.userId,
                vaultId: vId,
                fileId: entryId,
                keyVersion: kvTry,
                encryptionVersion: fmtTry,
              });
              return { fek };
            } catch (err) {
              lastError = err;
            }
          }
        }
      } finally {
        zeroizeBytes(unlockedKey);
      }
    }
    if (!hadAnyKey) {
      lockedCompartment = vId;
    }
  }

  // Fallback to VRK unwrap (v1/v2 or legacy entries)
  const vrkVerCandidates = Array.from(new Set([kVer, vkVer, 1].filter((n) => Number.isFinite(n) && n > 0)));
  for (const vTry of vrkVerCandidates) {
    try {
      const fek = await unwrapFileKey(vrk, wFek, entryId, vTry);
      return { fek };
    } catch (err) {
      lastError = err;
    }
  }

  return { fek: new Uint8Array(0), lockedCompartment, lastError };
}

export async function resolveFekForEntry(
  entry: FileEntry,
  vrk: Uint8Array,
  vaultCtx: VaultKeyAccess,
  override?: KeyEnvelope
): Promise<Uint8Array> {
  if (!entry.entryId) throw new Error('Missing entry ID');

  const candidates: KeyEnvelope[] = [];
  if (override?.wrappedFek) {
    candidates.push({
      wrappedFek: override.wrappedFek,
      keyVersion: override.keyVersion || entry.keyVersion || 1,
      vaultId: override.vaultId || entry.vaultId || '',
      keyWrapNonce: override.keyWrapNonce || entry.keyWrapNonce || '',
      vaultKeyVersion: override.vaultKeyVersion || entry.vaultKeyVersion || override.keyVersion || entry.keyVersion || 1,
      encryptionVersion: override.encryptionVersion || entry.encryptionVersion || E2EE_VERSION,
    });
  }
  if (entry.wrappedFek) {
    candidates.push({
      wrappedFek: entry.wrappedFek,
      keyVersion: entry.keyVersion || 1,
      vaultId: entry.vaultId || '',
      keyWrapNonce: entry.keyWrapNonce || '',
      vaultKeyVersion: entry.vaultKeyVersion || entry.keyVersion || 1,
      encryptionVersion: entry.encryptionVersion || E2EE_VERSION,
    });
  }
  if (candidates.length === 0) throw new Error('Missing wrapped key envelope');

  let lockedCompartment: string | undefined;
  let lastError: unknown = null;
  for (const cand of candidates) {
    const res = await tryUnwrapEnvelope(entry.entryId, vrk, vaultCtx, cand);
    if (res.fek.length > 0) return res.fek;
    if (res.lockedCompartment) lockedCompartment = res.lockedCompartment;
    if (res.lastError) lastError = res.lastError;
  }

  if (lockedCompartment) {
    throw new Error(`Vault compartment '${lockedCompartment}' is locked — unlock with your Long Master Password in Settings.`);
  }
  throw (lastError instanceof Error ? lastError : new Error('Key unwrap AEAD authentication failed'));
}

async function tryDecryptV2Bytes(
  cipherBytes: Uint8Array,
  fek: Uint8Array,
  fileId: string,
  keyVersions: number[],
  frameCandidates: number[]
): Promise<Uint8Array[] | null> {
  for (const kv of keyVersions) {
    for (const plainChunk of frameCandidates) {
      if (plainChunk <= 0) continue;
      const chunkMax = plainChunk + V2_OVERHEAD_BYTES;
      try {
        const parts: Uint8Array[] = [];
        for (let off = 0, idx = 0; off < cipherBytes.length; off += chunkMax, idx++) {
          const slice = cipherBytes.subarray(off, Math.min(cipherBytes.length, off + chunkMax));
          const pt = await decryptV2Chunk(fek, fileId, kv, idx, slice);
          parts.push(new Uint8Array(pt));
        }
        return parts;
      } catch {
        // Try next candidate
      }
    }
  }
  return null;
}

async function tryDecryptSecretStreamBytes(
  cipherBytes: Uint8Array,
  fek: Uint8Array,
  sHdr: string,
  fileId: string,
  keyVersions: number[],
  frameCandidates: number[]
): Promise<Uint8Array[] | null> {
  if (!sHdr) return null;
  for (const kv of keyVersions) {
    for (const plainChunk of frameCandidates) {
      if (plainChunk <= 0) continue;
      const chunkMax = plainChunk + SECRETSTREAM_ABYTES;
      try {
        const stream = await createDecryptStream(fek, sHdr, fileId, kv);
        const parts: Uint8Array[] = [];
        for (let off = 0, idx = 0; off < cipherBytes.length; off += chunkMax, idx++) {
          const slice = cipherBytes.subarray(off, Math.min(cipherBytes.length, off + chunkMax));
          const { plaintext } = stream.decryptChunk(slice, idx);
          parts.push(new Uint8Array(plaintext));
        }
        return parts;
      } catch {
        // Try next candidate
      }
    }
  }
  return null;
}

async function decryptCipherPayloadResilient(params: {
  cipherBytes: Uint8Array;
  fek: Uint8Array;
  fileId: string;
  effEncVer: string;
  effKeyVer: number;
  entryKeyVer?: number;
  streamHeader: string;
  frameSize: number;
}): Promise<Uint8Array[]> {
  const { cipherBytes, fek, fileId, effEncVer, effKeyVer, entryKeyVer, streamHeader, frameSize } = params;
  const keyVersions = Array.from(new Set([effKeyVer, entryKeyVer || 1, 1].filter((n) => Number.isFinite(n) && n > 0)));
  const v2Frames = Array.from(new Set([V2_PLAIN_CHUNK_SIZE, frameSize, PLAIN_CHUNK_SIZE].filter((n) => n > 0)));
  const streamFrames = Array.from(new Set([frameSize, PLAIN_CHUNK_SIZE, V2_PLAIN_CHUNK_SIZE].filter((n) => n > 0)));

  const isSeekableV2OrV3 = effEncVer === E2EE_VERSION_V2 || (effEncVer === E2EE_VERSION_V3 && !streamHeader);
  if (isSeekableV2OrV3) {
    const v2 = await tryDecryptV2Bytes(cipherBytes, fek, fileId, keyVersions, v2Frames);
    if (v2) return v2;
    const ss = await tryDecryptSecretStreamBytes(cipherBytes, fek, streamHeader, fileId, keyVersions, streamFrames);
    if (ss) return ss;
  } else {
    const ss = await tryDecryptSecretStreamBytes(cipherBytes, fek, streamHeader, fileId, keyVersions, streamFrames);
    if (ss) return ss;
    // If Agent re-encrypted a plaintext v1/v3 file on the fly via encryptV2FileStream, payload is e2ee-v2 AEAD
    const v2 = await tryDecryptV2Bytes(cipherBytes, fek, fileId, keyVersions, v2Frames);
    if (v2) return v2;
  }
  throw new Error('Unable to decrypt media payload with active vault keys');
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
  const isSeekableVideo =
    entry.encryptionVersion === E2EE_VERSION_V2 ||
    (entry.encryptionVersion === E2EE_VERSION_V3 && !entry.streamHeader);
  if (isVideo && isSeekableVideo && opts.quality !== 'original') {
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
          cacheOnly?: boolean;
          isPreview?: boolean;
          isPartialPreview?: boolean;
          wrappedFek?: string;
          keyVersion?: number;
          vaultKeyVersion?: number;
          keyWrapNonce?: string;
          vaultId?: string;
          encryptionVersion?: string;
          headTailUrl?: string;
          headAccessToken?: string;
          headTailAccessToken?: string;
          stageUrl?: string;
          stageStatus?: string;
          directDeviceUrl?: string;
        };
        if (plan.headTailUrl) {
          const htToken = plan.headAccessToken || plan.headTailAccessToken;
          const htBytes = htToken
            ? await downloadFromDriveDirect(plan.headTailUrl, htToken).catch(() => null)
            : await fetch(plan.headTailUrl).then(async (r) => (r.ok ? new Uint8Array(await r.arrayBuffer()) : null)).catch(() => null);
          if (htBytes) {
            const decoded = decodeHeadTailBundle(htBytes);
            const partsList = Array.from(decoded.entries()).map(([index, bytes]) => ({ index, bytes }));
            const cacheOnly = Boolean(plan.cacheOnly || plan.mode === 'preview_only');
            let stageMissing = false;
            if (!cacheOnly && plan.stageUrl && (plan.stageStatus === 'staging' || plan.stageStatus === 'ready')) {
              let stBytes: Uint8Array | null = null;
              const maxAttempts = plan.stageStatus === 'staging' ? 30 : 2;
              for (let attempt = 0; attempt < maxAttempts; attempt += 1) {
                const stResp = await fetch(plan.stageUrl).catch(() => null);
                if (stResp?.ok) {
                  stBytes = new Uint8Array(await stResp.arrayBuffer());
                  break;
                }
                if (stResp && stResp.status !== 404 && stResp.status !== 403) break;
                if (attempt + 1 < maxAttempts) await new Promise((r) => setTimeout(r, 1500));
              }
              if (stBytes) {
                const stMap = decodeHeadTailBundle(stBytes);
                for (const [index, bytes] of stMap.entries()) partsList.push({ index, bytes });
              } else {
                stageMissing = true;
              }
            } else if (!cacheOnly && plan.directDeviceUrl) {
              const dvResp = await fetch(plan.directDeviceUrl, { credentials: 'include' }).catch(() => null);
              if (dvResp?.ok) {
                const dvMap = decodeHeadTailBundle(new Uint8Array(await dvResp.arrayBuffer()));
                for (const [index, bytes] of dvMap.entries()) partsList.push({ index, bytes });
              }
            }
            partsList.sort((a, b) => a.index - b.index);
            if (partsList.length > 0 && (!stageMissing || cacheOnly || plan.isPreview || !plan.stageUrl)) {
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

  const cacheKey = `${deviceId}:${volumeKey}:${entry.entryId}:${entry.integrityHash || entry.modifiedAt || ''}`;

  const fetchFromNetwork = async () => {
    let hdrEncVer = '';
    let hdrWrappedFek = '';
    let hdrKeyVer = 0;
    let hdrVaultId = '';
    let hdrWrapNonce = '';
    let hdrVaultKeyVer = 0;
    let hdrFrameSize = 0;
    let hdrStreamHeader = '';
    let netCipher: Uint8Array | null = null;

    let cloudFailureReason = '';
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
      message?: string;
    }>('/api/transfers/resolve-source', {
      method: 'POST',
      body: JSON.stringify({ deviceId, volumeKey, fileId: entry.entryId }),
    }).catch((err: any) => {
      cloudFailureReason = err?.message ? `Source resolve failed: ${err.message}` : 'Source resolve failed';
      return null;
    });

    if (plan) {
      hdrEncVer = plan.encryptionVersion || '';
      hdrWrappedFek = plan.wrappedFek || '';
      hdrKeyVer = plan.keyVersion || 0;
      hdrVaultId = plan.vaultId || '';
      hdrWrapNonce = plan.keyWrapNonce || '';
      hdrVaultKeyVer = plan.vaultKeyVersion || 0;
      hdrFrameSize = plan.frameSize || 0;
      hdrStreamHeader = plan.streamHeader || '';
      if (plan.mode === 'offline_unavail' && plan.message) {
        cloudFailureReason = plan.message;
      }
    }

    let cloudMissingOnOrigin = false;
    if (plan?.mode === 'gdrive_direct' && plan.downloadUrl && plan.accessToken) {
      netCipher = await downloadFromDriveDirect(plan.downloadUrl, plan.accessToken).catch((err: any) => {
        const msg = String(err?.message || 'HTTP error');
        cloudMissingOnOrigin = msg.includes('(404)') || msg.includes('(410)');
        cloudFailureReason = `Google Drive fetch failed: ${msg}`;
        return null;
      });
    } else if (plan?.mode === 's3_direct' && plan.downloadUrl) {
      const s3Resp = await fetch(plan.downloadUrl).catch((err: any) => {
        cloudFailureReason = `Cloud S3 fetch failed: ${err?.message || 'Network error'}`;
        return null;
      });
      if (s3Resp?.ok) {
        netCipher = new Uint8Array(await s3Resp.arrayBuffer());
      } else if (s3Resp) {
        cloudMissingOnOrigin = s3Resp.status === 404 || s3Resp.status === 410;
        cloudFailureReason = `Cloud S3 fetch returned HTTP ${s3Resp.status}`;
      }
    }

    if (!netCipher && cloudMissingOnOrigin && plan && (plan.mode === 'gdrive_direct' || plan.mode === 's3_direct')) {
      const restagePlan = await apiFetch<typeof plan>('/api/transfers/resolve-source', {
        method: 'POST',
        body: JSON.stringify({ deviceId, volumeKey, fileId: entry.entryId, skipCloudCache: true }),
      }).catch(() => null);
      if (restagePlan?.mode === 'agent_online' && restagePlan.canStageToDrive) {
        const ready = await triggerOnDemandDrivePull(deviceId, volumeKey, entry.entryId!, 0, 0, true).catch((err: any) => {
          cloudFailureReason = `On-demand cloud stage failed: ${err?.message || 'Agent stage error'}`;
          return null;
        });
        if (ready) {
          netCipher = await downloadFromDriveDirect(ready.downloadUrl, ready.accessToken).catch((err: any) => {
            cloudFailureReason = `Staged cloud download failed: ${err?.message || 'HTTP error'}`;
            return null;
          });
          if (netCipher) {
            if (ready.encryptionVersion || ready.wrappedFek) {
              hdrEncVer = ready.encryptionVersion || hdrEncVer;
              hdrWrappedFek = ready.wrappedFek || hdrWrappedFek;
              hdrKeyVer = ready.keyVersion || hdrKeyVer;
              hdrVaultId = ready.vaultId || hdrVaultId;
              hdrWrapNonce = ready.keyWrapNonce || hdrWrapNonce;
              hdrVaultKeyVer = ready.vaultKeyVersion || hdrVaultKeyVer;
              hdrFrameSize = ready.frameSize || hdrFrameSize;
              hdrStreamHeader = ready.streamHeader !== undefined ? ready.streamHeader : hdrStreamHeader;
            } else {
              const refreshed = await apiFetch<typeof plan>('/api/transfers/resolve-source', {
                method: 'POST',
                body: JSON.stringify({ deviceId, volumeKey, fileId: entry.entryId }),
              }).catch(() => null);
              if (refreshed) {
                hdrEncVer = refreshed.encryptionVersion || hdrEncVer;
                hdrWrappedFek = refreshed.wrappedFek || hdrWrappedFek;
                hdrKeyVer = refreshed.keyVersion || hdrKeyVer;
                hdrVaultId = refreshed.vaultId || hdrVaultId;
                hdrWrapNonce = refreshed.keyWrapNonce || hdrWrapNonce;
                hdrVaultKeyVer = refreshed.vaultKeyVersion || hdrVaultKeyVer;
                hdrFrameSize = refreshed.frameSize || hdrFrameSize;
                hdrStreamHeader = refreshed.streamHeader || hdrStreamHeader;
              }
            }
          }
        }
      }
    }

    if (!netCipher && plan?.mode === 'agent_online' && plan.canStageToDrive) {
      const ready = await triggerOnDemandDrivePull(deviceId, volumeKey, entry.entryId!).catch((err: any) => {
        cloudFailureReason = `On-demand cloud stage failed: ${err?.message || 'Agent stage error'}`;
        return null;
      });
      if (ready) {
        netCipher = await downloadFromDriveDirect(ready.downloadUrl, ready.accessToken).catch((err: any) => {
          cloudFailureReason = `Staged cloud download failed: ${err?.message || 'HTTP error'}`;
          return null;
        });
        if (netCipher) {
          if (ready.encryptionVersion || ready.wrappedFek) {
            hdrEncVer = ready.encryptionVersion || hdrEncVer;
            hdrWrappedFek = ready.wrappedFek || hdrWrappedFek;
            hdrKeyVer = ready.keyVersion || hdrKeyVer;
            hdrVaultId = ready.vaultId || hdrVaultId;
            hdrWrapNonce = ready.keyWrapNonce || hdrWrapNonce;
            hdrVaultKeyVer = ready.vaultKeyVersion || hdrVaultKeyVer;
            hdrFrameSize = ready.frameSize || hdrFrameSize;
            hdrStreamHeader = ready.streamHeader !== undefined ? ready.streamHeader : hdrStreamHeader;
          } else {
            const refreshed = await apiFetch<typeof plan>('/api/transfers/resolve-source', {
              method: 'POST',
              body: JSON.stringify({ deviceId, volumeKey, fileId: entry.entryId }),
            }).catch(() => null);
            if (refreshed) {
              hdrEncVer = refreshed.encryptionVersion || hdrEncVer;
              hdrWrappedFek = refreshed.wrappedFek || hdrWrappedFek;
              hdrKeyVer = refreshed.keyVersion || hdrKeyVer;
              hdrVaultId = refreshed.vaultId || hdrVaultId;
              hdrWrapNonce = refreshed.keyWrapNonce || hdrWrapNonce;
              hdrVaultKeyVer = refreshed.vaultKeyVersion || hdrVaultKeyVer;
              hdrFrameSize = refreshed.frameSize || hdrFrameSize;
              hdrStreamHeader = refreshed.streamHeader || hdrStreamHeader;
            }
          }
        }
      }
    } else if (!netCipher && plan?.mode === 'agent_online' && !plan.canStageToDrive) {
      cloudFailureReason = 'No active Cloud storage headroom for on-demand stage — trying WebSocket relay';
    }

    if (!netCipher) {
      const qs = new URLSearchParams({ deviceId, volumeKey, fileId: entry.entryId! });
      let resp = await fetch(`/api/transfers/download?${qs.toString()}`, { credentials: 'include' });
      if (resp.status === 503) {
        await new Promise((r) => setTimeout(r, 1500));
        resp = await fetch(`/api/transfers/download?${qs.toString()}`, { credentials: 'include' });
      }
      if (!resp.ok) {
        const errJson = await resp.json().catch(() => ({}));
        const codeTag = errJson.code ? `[${errJson.code}] ` : `[HTTP ${resp.status}] `;
        const relayMsg = errJson.error || `Relay download failed (${resp.status})`;
        const extra = cloudFailureReason ? ` (Cloud step: ${cloudFailureReason})` : '';
        throw new Error(`${codeTag}${relayMsg}${extra}`);
      }
      hdrEncVer = resp.headers.get('X-Cloudora-E2EE') || hdrEncVer;
      hdrWrappedFek = resp.headers.get('X-Cloudora-Wrapped-Fek') || hdrWrappedFek;
      hdrStreamHeader = resp.headers.get('X-Cloudora-Stream-Header') || hdrStreamHeader;
      hdrKeyVer = Number(resp.headers.get('X-Cloudora-Key-Version') || 0) || hdrKeyVer;
      hdrVaultId = resp.headers.get('X-Cloudora-Vault-Id') || hdrVaultId;
      hdrWrapNonce = resp.headers.get('X-Cloudora-Key-Wrap-Nonce') || hdrWrapNonce;
      hdrVaultKeyVer = Number(resp.headers.get('X-Cloudora-Vault-Key-Version') || 0) || hdrVaultKeyVer;
      hdrFrameSize = Number(resp.headers.get('X-Cloudora-Frame-Size') || 0) || hdrFrameSize;
      netCipher = new Uint8Array(await resp.arrayBuffer());
    }

    return {
      cipherBytes: netCipher,
      hdrEncVer,
      hdrWrappedFek,
      hdrKeyVer,
      hdrVaultId,
      hdrWrapNonce,
      hdrVaultKeyVer,
      hdrFrameSize,
      hdrStreamHeader,
    };
  };

  const tryDecryptFetched = async (fetched: Awaited<ReturnType<typeof fetchFromNetwork>>) => {
    const effEncVer = fetched.hdrEncVer || entry.encryptionVersion || E2EE_VERSION_V3;
    const effKeyVer = fetched.hdrKeyVer || entry.keyVersion || 1;
    const fek = await resolveFekForEntry(entry, vrk, vaultCtx, {
      wrappedFek: fetched.hdrWrappedFek,
      keyVersion: effKeyVer,
      vaultId: fetched.hdrVaultId,
      keyWrapNonce: fetched.hdrWrapNonce,
      vaultKeyVersion: fetched.hdrVaultKeyVer,
      encryptionVersion: effEncVer,
    });
    try {
      const plainParts = await decryptCipherPayloadResilient({
        cipherBytes: fetched.cipherBytes,
        fek,
        fileId: entry.entryId!,
        effEncVer,
        effKeyVer,
        entryKeyVer: entry.keyVersion,
        streamHeader: fetched.hdrStreamHeader || entry.streamHeader || '',
        frameSize: fetched.hdrFrameSize || entry.frameSize || 0,
      });
      return new Blob(plainParts as BlobPart[], { type: mime });
    } finally {
      zeroizeBytes(fek);
    }
  };

  const runViewerFetch = async (): Promise<{ blob: Blob; isPartialPreview: boolean }> => {
    const cachedCipher = await getCachedEncryptedFile(cacheKey);
    if (cachedCipher && cachedCipher.byteLength > 0) {
      try {
        const blob = await tryDecryptFetched({
          cipherBytes: cachedCipher,
          hdrEncVer: '',
          hdrWrappedFek: '',
          hdrKeyVer: 0,
          hdrVaultId: '',
          hdrWrapNonce: '',
          hdrVaultKeyVer: 0,
          hdrFrameSize: 0,
          hdrStreamHeader: '',
        });
        return { blob, isPartialPreview: false };
      } catch {
        // Evict stale or corrupt cached ciphertext blob and fetch fresh from network
        await deleteCachedEncryptedFile(cacheKey);
      }
    }

    const fresh = await fetchFromNetwork();
    const blob = await tryDecryptFetched(fresh);
    await putCachedEncryptedFile(cacheKey, fresh.cipherBytes);
    return { blob, isPartialPreview: false };
  };

  if (opts.quality === 'original' || opts.mode === 'continue') {
    return runViewerFetch();
  }

  const memHit = getCachedViewerBlob(cacheKey);
  if (memHit) {
    return { blob: memHit, isPartialPreview: false };
  }
  const existingFlight = inflightViewerBlobs.get(cacheKey);
  if (existingFlight) {
    return existingFlight;
  }
  const flightPromise = runViewerFetch()
    .then((res) => {
      if (!res.isPartialPreview && res.blob.size <= 24 * 1024 * 1024) {
        putCachedViewerBlob(cacheKey, res.blob);
      }
      return res;
    })
    .finally(() => {
      inflightViewerBlobs.delete(cacheKey);
    });
  inflightViewerBlobs.set(cacheKey, flightPromise);
  return flightPromise;
}

const MAX_VIEWER_BLOB_LRU = 24;
const viewerBlobLru = new Map<string, Blob>();
const inflightViewerBlobs = new Map<string, Promise<{ blob: Blob; isPartialPreview: boolean }>>();

function getCachedViewerBlob(key: string): Blob | null {
  const hit = viewerBlobLru.get(key);
  if (!hit) return null;
  viewerBlobLru.delete(key);
  viewerBlobLru.set(key, hit);
  return hit;
}

function putCachedViewerBlob(key: string, blob: Blob) {
  if (viewerBlobLru.has(key)) viewerBlobLru.delete(key);
  viewerBlobLru.set(key, blob);
  while (viewerBlobLru.size > MAX_VIEWER_BLOB_LRU) {
    const oldest = viewerBlobLru.keys().next().value;
    if (!oldest) break;
    viewerBlobLru.delete(oldest);
  }
}

/**
 * Prefetches full-res photo payloads for adjacent viewer slides (Next/Prev) into RAM + IDB
 * so swiping between photos renders instantaneously without waiting on Drive/Agent round-trips.
 */
export function prefetchViewerMedia(
  entries: FileEntry[],
  vrk: Uint8Array | null,
  vaultCtx: VaultKeyAccess
): void {
  if (!vrk || entries.length === 0) return;
  const photoCandidates = entries.filter((e) => {
    if (!e?.entryId || !e.deviceId) return false;
    const isVid = e.mediaKind === 'video' || e.mimeCategory === 'video';
    if (isVid) return false;
    const isPhoto =
      e.mediaKind === 'photo' ||
      e.mimeCategory === 'image' ||
      /\.(jpe?g|png|webp|gif|bmp|avif|heic|heif)$/i.test(e.name || '');
    return isPhoto && (e.plainSize || e.size || 0) <= 24 * 1024 * 1024;
  });

  // Serialize neighbor preloads behind a max-2 worker loop so we never flood the Agent
  const queue = photoCandidates.slice(0, 3);
  const runNext = async () => {
    while (queue.length > 0) {
      const next = queue.shift();
      if (!next) break;
      await decryptEntryForViewer(next, vrk, vaultCtx, { quality: 'standard' }).catch(() => {});
    }
  };
  void runNext();
}
