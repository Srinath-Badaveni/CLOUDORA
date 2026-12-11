import { apiFetch } from '../api/client';
import {
  decryptTransitChunk,
  decryptV2Chunk,
  deriveTransitKey,
  E2EE_VERSION_V2,
  E2EE_VERSION_V3,
  generateTransitBoxKeyPair,
  sealKeyPayloadForAgent,
  V2_OVERHEAD_BYTES,
  V2_PLAIN_CHUNK_SIZE,
  zeroizeBytes,
} from '../crypto/e2ee';
import { FileEntry } from '../types';
import { downloadFromDriveDirect, triggerOnDemandDrivePull } from './googleDriveClient';
import { getCachedEncryptedFile } from './localMediaCache';
import { inferMediaMime, resolveFekForEntry, VaultKeyAccess } from './mediaDecrypt';

interface ResolvePlan {
  mode: 'gdrive_direct' | 's3_direct' | 'agent_online' | 'agent_offline';
  downloadUrl?: string;
  accessToken?: string;
  directUrl?: string;
  directToken?: string;
  canStageToDrive?: boolean;
  wrappedFek?: string;
  keyVersion?: number;
  vaultId?: string;
  keyWrapNonce?: string;
  vaultKeyVersion?: number;
  encryptionVersion?: string;
}

interface VideoCachePlan {
  headTailUrl: string;
  headAccessToken?: string;
  headChunkCount: number;
  isPartialPreview: boolean;
  wrappedFek?: string;
  keyVersion?: number;
  vaultId?: string;
  keyWrapNonce?: string;
  vaultKeyVersion?: number;
  encryptionVersion?: string;
}

interface VideoCachePlanProbe {
  headTailUrl?: string;
  isPartialPreview?: boolean;
}

interface E2eeMetaResp {
  agentBoxPub?: string;
  keyVersion?: number;
  streamHeader?: string;
  wrappedFek?: string;
  vaultId?: string;
  keyWrapNonce?: string;
  vaultKeyVersion?: number;
  encryptionVersion?: string;
}

interface VideoStreamSession {
  streamId: string;
  plainTotal: number;
  mime: string;
  handleRange: (rangeHeader: string) => Promise<{
    ok: boolean;
    status: number;
    body?: ArrayBuffer;
    headers?: Record<string, string>;
    error?: string;
  }>;
  destroy: () => void;
}

const sessions = new Map<string, VideoStreamSession>();
let swListenerAttached = false;

function ensureSwListener(): void {
  if (swListenerAttached || typeof navigator === 'undefined' || !('serviceWorker' in navigator)) return;
  swListenerAttached = true;
  navigator.serviceWorker.addEventListener('message', (event: MessageEvent) => {
    const data = event.data;
    if (!data || data.type !== 'CLOUDORA_STREAM_RANGE') return;
    const port = event.ports?.[0];
    if (!port) return;
    const session = sessions.get(String(data.streamId || ''));
    if (!session) {
      port.postMessage({ ok: false, status: 404, error: 'Stream session closed' });
      return;
    }
    session
      .handleRange(String(data.range || ''))
      .then((res) => {
        if (res.ok && res.body) {
          port.postMessage(res, [res.body]);
        } else {
          port.postMessage(res);
        }
      })
      .catch((err: unknown) => {
        port.postMessage({
          ok: false,
          status: 500,
          error: err instanceof Error ? err.message : 'Stream range failed',
        });
      });
  });
}

function parseByteRange(rangeHeader: string, totalSize: number): { start: number; end: number; isRange: boolean } {
  const maxOpenWindow = 2 * V2_PLAIN_CHUNK_SIZE; // Cap open-ended browser reads at 2 MiB
  if (!rangeHeader) {
    return {
      start: 0,
      end: Math.min(totalSize - 1, maxOpenWindow - 1),
      isRange: false,
    };
  }
  const match = /^bytes=(\d*)-(\d*)$/i.exec(rangeHeader.trim());
  if (!match) {
    return {
      start: 0,
      end: Math.min(totalSize - 1, maxOpenWindow - 1),
      isRange: true,
    };
  }
  const [, rawStart, rawEnd] = match;
  if (rawStart === '' && rawEnd !== '') {
    const suffix = Number.parseInt(rawEnd, 10) || 0;
    const start = Math.max(0, totalSize - suffix);
    return { start, end: totalSize - 1, isRange: true };
  }
  const start = Math.max(0, Number.parseInt(rawStart, 10) || 0);
  if (rawEnd === '') {
    const endChunkBoundary = (Math.floor(start / V2_PLAIN_CHUNK_SIZE) + 1) * V2_PLAIN_CHUNK_SIZE - 1;
    const end = Math.min(totalSize - 1, Math.max(endChunkBoundary, start + V2_PLAIN_CHUNK_SIZE - 1));
    return { start, end, isRange: true };
  }
  const parsedEnd = Number.parseInt(rawEnd, 10);
  const end = Math.min(totalSize - 1, Math.max(start, Number.isFinite(parsedEnd) ? parsedEnd : start));
  return { start, end, isRange: true };
}

function parseTransitFrames(
  raw: Uint8Array,
  transferId: string,
  offset: number,
  transitKey: Uint8Array
): Promise<Uint8Array> {
  return (async () => {
    const view = new DataView(raw.buffer, raw.byteOffset, raw.byteLength);
    const outChunks: Uint8Array[] = [];
    let totalLen = 0;
    let pos = 0;
    while (pos + 8 <= raw.byteLength) {
      const chunkIdx = view.getInt32(pos, false);
      const cLen = view.getInt32(pos + 4, false);
      pos += 8;
      if (cLen <= 0 || pos + cLen > raw.byteLength) {
        throw new Error(`Invalid transit frame length (${cLen})`);
      }
      const cipherSlice = raw.subarray(pos, pos + cLen);
      pos += cLen;
      const aad = `${transferId}|${offset}|${chunkIdx}`;
      const plain = await decryptTransitChunk(transitKey, cipherSlice, aad);
      outChunks.push(plain);
      totalLen += plain.byteLength;
    }
    const merged = new Uint8Array(totalLen);
    let cursor = 0;
    for (const c of outChunks) {
      merged.set(c, cursor);
      cursor += c.byteLength;
    }
    return merged;
  })();
}

/**
 * Checks whether progressive Service-Worker Range streaming should handle this video.
 * Always falls back gracefully to `decryptEntryForViewer` when false or unavailable.
 */
export async function canStreamVideoProgressive(
  entry: FileEntry,
  quality: 'standard' | 'original'
): Promise<boolean> {
  if (typeof navigator === 'undefined' || !('serviceWorker' in navigator) || !navigator.serviceWorker.controller) {
    return false;
  }
  const isSeekableEntry =
    entry.encryptionVersion === E2EE_VERSION_V2 ||
    (entry.encryptionVersion === E2EE_VERSION_V3 && !entry.streamHeader);
  if (!entry.entryId || !isSeekableEntry) return false;
  const plainSize = Number(entry.plainSize || entry.size || 0);
  if (plainSize <= 2 * 1024 * 1024) return false;
  if (quality !== 'original') {
    // Check live stream-plan so freshly uploaded/cached videos without refreshed DTO still serve only video_cache
    const deviceIdProbe = entry.deviceId || '';
    const volumeKeyProbe = entry.volumeKey || 'internal';
    let standardPlan: VideoCachePlanProbe | null = null;
    if (deviceIdProbe) {
      const qs = new URLSearchParams({
        deviceId: deviceIdProbe,
        volumeKey: volumeKeyProbe,
        fileId: entry.entryId,
        quality: 'standard',
      });
      standardPlan = await fetch(`/api/transfers/video-cache/stream-plan?${qs.toString()}`, {
        credentials: 'include',
      })
        .then((r) => (r.ok ? r.json() as Promise<VideoCachePlanProbe> : null))
        .catch(() => null);
    }
    if (standardPlan?.headTailUrl) return !standardPlan.isPartialPreview;
    if (entry.hasVideoCache) return false;
  }

  const deviceId = entry.deviceId || '';
  const volumeKey = entry.volumeKey || 'internal';
  const cacheKey = `${deviceId}:${volumeKey}:${entry.entryId}:${entry.integrityHash || entry.modifiedAt || ''}`;
  const localCached = await getCachedEncryptedFile(cacheKey).catch(() => null);
  if (localCached && localCached.byteLength > 0) return false;
  return true;
}

export async function createProgressiveVideoStream(
  entry: FileEntry,
  vrk: Uint8Array,
  vaultCtx: VaultKeyAccess,
  quality: 'standard' | 'original' = 'original'
): Promise<{ streamUrl: string; destroy: () => void }> {
  ensureSwListener();

  const fileId = entry.entryId!;
  const deviceId = entry.deviceId || '';
  const volumeKey = entry.volumeKey || 'internal';
  const plainTotal = Number(entry.plainSize || entry.size || 0);
  const mime = inferMediaMime(entry);
  const streamId = `${fileId}_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 7)}`;

  let destroyed = false;
  let fek: Uint8Array | null = null;
  let keyVersion = entry.keyVersion || 1;
  let cloudPlan: ResolvePlan | null = null;
  let videoCachePlan: VideoCachePlan | null = null;
  let initPromise: Promise<void> | null = null;
  let backgroundStageStarted = false;

  // Ephemeral Transit E2EE state for fast Range windows before Drive background upload completes
  let transitPromise: Promise<{
    transitKey: Uint8Array;
    clientPubB64: string;
    sealedKey: string;
  }> | null = null;
  let activeTransitKey: Uint8Array | null = null;
  let activeEphPriv: Uint8Array | null = null;

  // Bounded 24-chunk (~24 MiB) LRU cache + deduplicated in-flight promises
  const MAX_CACHE_CHUNKS = 24;
  const chunkCache = new Map<number, Uint8Array>();
  const pendingChunks = new Map<number, Promise<Uint8Array>>();

  const putChunkCache = (idx: number, data: Uint8Array) => {
    if (destroyed) return;
    if (chunkCache.has(idx)) chunkCache.delete(idx);
    chunkCache.set(idx, data);
    while (chunkCache.size > MAX_CACHE_CHUNKS) {
      const oldestKey = chunkCache.keys().next().value;
      if (oldestKey === undefined) break;
      chunkCache.delete(oldestKey);
    }
  };

  const ensureInitialized = () => {
    if (initPromise) return initPromise;
    initPromise = (async () => {
      if (quality === 'standard') {
        const qs = new URLSearchParams({ deviceId, volumeKey, fileId, quality: 'standard' });
        const cachePlan = await fetch(`/api/transfers/video-cache/stream-plan?${qs.toString()}`, {
          credentials: 'include',
        })
          .then((r) => (r.ok ? r.json() as Promise<VideoCachePlan> : null))
          .catch(() => null);
        if (destroyed) throw new Error('Stream destroyed');
        if (cachePlan?.headTailUrl && !cachePlan.isPartialPreview && Number(cachePlan.headChunkCount) > 0) {
          videoCachePlan = cachePlan;
          keyVersion = cachePlan.keyVersion || entry.keyVersion || 1;
          const resolvedFek = await resolveFekForEntry(entry, vrk, vaultCtx, cachePlan);
          if (destroyed) {
            zeroizeBytes(resolvedFek);
            throw new Error('Stream destroyed');
          }
          fek = resolvedFek;
          return;
        }
      }

      const plan = await apiFetch<ResolvePlan>('/api/transfers/resolve-source', {
        method: 'POST',
        body: JSON.stringify({ deviceId, volumeKey, fileId }),
      });
      if (destroyed) throw new Error('Stream destroyed');
      cloudPlan = plan;
      keyVersion = plan.keyVersion || entry.keyVersion || 1;
      const resolvedFek = await resolveFekForEntry(entry, vrk, vaultCtx, plan);
      if (destroyed) {
        zeroizeBytes(resolvedFek);
        throw new Error('Stream destroyed');
      }
      fek = resolvedFek;

      if (plan.mode === 'agent_online' && plan.directUrl && plan.directToken) {
        const canFetchDirect =
          typeof window === 'undefined' ||
          window.location.protocol === 'http:' ||
          plan.directUrl.startsWith('https://');
        if (canFetchDirect) {
          const baseLan = plan.directUrl.replace(/\/+$/, '');
          const pingOk = await fetch(`${baseLan}/direct/ping`, { signal: AbortSignal.timeout(1200) })
            .then((r) => r.ok)
            .catch(() => false);
          if (pingOk && !destroyed) {
            cloudPlan = {
              ...(cloudPlan || plan),
              mode: 's3_direct',
              downloadUrl: `${baseLan}/direct/file?fileId=${encodeURIComponent(fileId)}&volumeKey=${encodeURIComponent(volumeKey)}&token=${encodeURIComponent(plan.directToken)}`,
            };
          }
        }
      }

      if (cloudPlan?.mode === 'agent_online' && plan.canStageToDrive && !backgroundStageStarted) {
        backgroundStageStarted = true;
        void triggerOnDemandDrivePull(deviceId, volumeKey, fileId)
          .then((ready) => {
            if (destroyed || !ready?.downloadUrl) return;
            cloudPlan = {
              ...(cloudPlan || plan),
              mode: 'gdrive_direct',
              downloadUrl: ready.downloadUrl,
              accessToken: ready.accessToken,
            };
          })
          .catch(() => {});
      }
    })();
    return initPromise;
  };

  const ensureTransit = () => {
    if (transitPromise) return transitPromise;
    transitPromise = (async () => {
      await ensureInitialized();
      if (!fek) throw new Error('FEK unavailable');
      const meta = await apiFetch<E2eeMetaResp>(
        `/api/transfers/e2ee-meta?deviceId=${encodeURIComponent(deviceId)}&volumeKey=${encodeURIComponent(volumeKey)}&fileId=${encodeURIComponent(fileId)}`
      );
      if (!meta.agentBoxPub) {
        throw new Error('Agent transit key unavailable');
      }
      const kp = await generateTransitBoxKeyPair();
      activeEphPriv = kp.privateKey;
      const tk = await deriveTransitKey(kp.privateKey, kp.publicKey, meta.agentBoxPub);
      activeTransitKey = tk;
      const sealedKey = await sealKeyPayloadForAgent({
        transitKey: tk,
        fek,
        streamHeader: meta.streamHeader || entry.streamHeader || '',
        fileId,
        keyVersion: meta.keyVersion || keyVersion,
      });
      return {
        transitKey: tk,
        clientPubB64: kp.publicKeyB64,
        sealedKey,
      };
    })();
    return transitPromise;
  };

  const fetchCloudRangeChunk = async (plan: ResolvePlan, chunkIdx: number, plainLen: number): Promise<Uint8Array> => {
    if (!fek) throw new Error('FEK not loaded');
    const cipherStride = V2_PLAIN_CHUNK_SIZE + V2_OVERHEAD_BYTES;
    const cOffset = chunkIdx * cipherStride;
    const cLen = plainLen + V2_OVERHEAD_BYTES;
    let cipherSlice: Uint8Array;
    if (plan.mode === 'gdrive_direct' && plan.downloadUrl && plan.accessToken) {
      cipherSlice = await downloadFromDriveDirect(plan.downloadUrl, plan.accessToken, cOffset, cLen);
    } else if (plan.mode === 's3_direct' && plan.downloadUrl) {
      const resp = await fetch(plan.downloadUrl, {
        headers: { Range: `bytes=${cOffset}-${cOffset + cLen - 1}` },
      });
      if (resp.status !== 206) {
        await resp.body?.cancel();
        const err: any = new Error(`Cloud S3 range returned HTTP ${resp.status}`);
        err.status = resp.status;
        throw err;
      }
      cipherSlice = new Uint8Array(await resp.arrayBuffer());
      if (cipherSlice.byteLength !== cLen) {
        throw new Error(`Cloud S3 range returned ${cipherSlice.byteLength} bytes; expected ${cLen}`);
      }
    } else {
      throw new Error('No direct cloud source');
    }
    return decryptV2Chunk(fek, fileId, keyVersion, chunkIdx, cipherSlice);
  };

  const fetchVideoCacheRangeChunk = async (
    plan: VideoCachePlan,
    chunkIdx: number,
    plainLen: number
  ): Promise<Uint8Array> => {
    if (!fek) throw new Error('FEK not loaded');
    if (chunkIdx >= plan.headChunkCount) throw new Error(`Video cache chunk ${chunkIdx} is unavailable`);
    const cipherLen = plainLen + V2_OVERHEAD_BYTES;
    const chunkStride = V2_PLAIN_CHUNK_SIZE + V2_OVERHEAD_BYTES;
    const bundleOffset = 4 + chunkIdx * (8 + chunkStride);
    const bundleLength = 8 + cipherLen;
    let record: Uint8Array;
    if (plan.headAccessToken) {
      record = await downloadFromDriveDirect(plan.headTailUrl, plan.headAccessToken, bundleOffset, bundleLength);
    } else {
      const resp = await fetch(plan.headTailUrl, {
        headers: { Range: `bytes=${bundleOffset}-${bundleOffset + bundleLength - 1}` },
      });
      if (resp.status !== 206) {
        await resp.body?.cancel();
        throw new Error(`Video cache range returned HTTP ${resp.status}`);
      }
      record = new Uint8Array(await resp.arrayBuffer());
      if (record.byteLength !== bundleLength) {
        throw new Error(`Video cache range returned ${record.byteLength} bytes; expected ${bundleLength}`);
      }
    }

    if (record.byteLength < 8) throw new Error('Video cache returned a truncated chunk record');
    const view = new DataView(record.buffer, record.byteOffset, record.byteLength);
    const recordIndex = view.getInt32(0, false);
    const recordLength = view.getInt32(4, false);
    if (recordIndex !== chunkIdx || recordLength !== cipherLen || record.byteLength !== 8 + recordLength) {
      throw new Error(`Video cache chunk record mismatch at index ${chunkIdx}`);
    }
    return decryptV2Chunk(fek, fileId, keyVersion, chunkIdx, record.subarray(8));
  };

  const fetchAgentRangeChunk = async (chunkIdx: number, plainLen: number): Promise<Uint8Array> => {
    const tx = await ensureTransit();
    const plainOffset = chunkIdx * V2_PLAIN_CHUNK_SIZE;
    const qs = new URLSearchParams({
      deviceId,
      volumeKey,
      fileId,
      offset: String(plainOffset),
      length: String(plainLen),
      clientEphPub: tx.clientPubB64,
      sealedKey: tx.sealedKey,
    });
    const resp = await fetch(`/api/transfers/range?${qs.toString()}`, { credentials: 'include' });
    if (!resp.ok) {
      throw new Error(`Agent range stream failed (${resp.status})`);
    }
    const transferId = resp.headers.get('X-Cloudora-Transfer-Id') || '';
    const transitMode = resp.headers.get('X-Cloudora-Transit-E2EE') || '';
    const raw = new Uint8Array(await resp.arrayBuffer());
    if (transitMode === 'transit-e2ee-v1' && transferId) {
      return parseTransitFrames(raw, transferId, plainOffset, tx.transitKey);
    }
    return raw;
  };

  const getPlainChunk = (chunkIdx: number): Promise<Uint8Array> => {
    const cached = chunkCache.get(chunkIdx);
    if (cached) {
      // Touch LRU position
      chunkCache.delete(chunkIdx);
      chunkCache.set(chunkIdx, cached);
      return Promise.resolve(cached);
    }
    const inFlight = pendingChunks.get(chunkIdx);
    if (inFlight) return inFlight;

    const p = (async () => {
      try {
        await ensureInitialized();
        if (destroyed) throw new Error('Stream destroyed');
        const plainStart = chunkIdx * V2_PLAIN_CHUNK_SIZE;
        const plainLen = Math.min(V2_PLAIN_CHUNK_SIZE, Math.max(0, plainTotal - plainStart));
        const curPlan = cloudPlan;

        let plain: Uint8Array | null = null;
        if (videoCachePlan) {
          plain = await fetchVideoCacheRangeChunk(videoCachePlan, chunkIdx, plainLen);
        } else if (curPlan && (curPlan.mode === 'gdrive_direct' || curPlan.mode === 's3_direct') && curPlan.downloadUrl) {
          try {
            plain = await fetchCloudRangeChunk(curPlan, chunkIdx, plainLen);
          } catch (err: any) {
            const msg = String(err?.message || '');
            const missing = err?.status === 404 || err?.status === 410 || msg.includes('(404)') || msg.includes('(410)');
            if (missing) {
              const restage = await apiFetch<ResolvePlan>('/api/transfers/resolve-source', {
                method: 'POST',
                body: JSON.stringify({ deviceId, volumeKey, fileId, skipCloudCache: true }),
              }).catch(() => null);
              if (restage) {
                cloudPlan = restage;
                if (restage.mode === 'agent_online' && restage.canStageToDrive && !backgroundStageStarted) {
                  backgroundStageStarted = true;
                  void triggerOnDemandDrivePull(deviceId, volumeKey, fileId, 0, 0, true)
                    .then((ready) => {
                      if (!destroyed && ready?.downloadUrl) {
                        cloudPlan = {
                          ...(cloudPlan || restage),
                          mode: 'gdrive_direct',
                          downloadUrl: ready.downloadUrl,
                          accessToken: ready.accessToken,
                        };
                      }
                    })
                    .catch(() => {});
                }
              }
            } else {
              throw err;
            }
          }
        }

        if (!plain) {
          plain = await fetchAgentRangeChunk(chunkIdx, plainLen);
        }
        putChunkCache(chunkIdx, plain);
        return plain;
      } finally {
        pendingChunks.delete(chunkIdx);
      }
    })();

    pendingChunks.set(chunkIdx, p);
    return p;
  };

  const session: VideoStreamSession = {
    streamId,
    plainTotal,
    mime,
    handleRange: async (rangeHeader: string) => {
      if (destroyed) return { ok: false, status: 404, error: 'Stream destroyed' };
      const { start, end } = parseByteRange(rangeHeader, plainTotal);
      if (start >= plainTotal) {
        return {
          ok: false,
          status: 416,
          error: 'Range Not Satisfiable',
        };
      }
      const firstChunk = Math.floor(start / V2_PLAIN_CHUNK_SIZE);
      const lastChunk = Math.floor(end / V2_PLAIN_CHUNK_SIZE);
      const outLen = end - start + 1;
      const out = new Uint8Array(outLen);
      let cursor = 0;

      for (let c = firstChunk; c <= lastChunk; c++) {
        const chunkBytes = await getPlainChunk(c);
        const cGlobalStart = c * V2_PLAIN_CHUNK_SIZE;
        const sliceStart = Math.max(0, start - cGlobalStart);
        const sliceEnd = Math.min(chunkBytes.byteLength, end - cGlobalStart + 1);
        const slice = chunkBytes.subarray(sliceStart, sliceEnd);
        out.set(slice, cursor);
        cursor += slice.byteLength;
      }

      const finalBody = cursor === out.byteLength ? out : out.slice(0, cursor);
      const actualEnd = start + finalBody.byteLength - 1;
      return {
        ok: true,
        status: 206,
        body: finalBody.buffer.slice(finalBody.byteOffset, finalBody.byteOffset + finalBody.byteLength),
        headers: {
          'Content-Type': mime,
          'Content-Length': String(finalBody.byteLength),
          'Content-Range': `bytes ${start}-${actualEnd}/${plainTotal}`,
          'Accept-Ranges': 'bytes',
          'Cache-Control': 'no-store',
        },
      };
    },
    destroy: () => {
      if (destroyed) return;
      destroyed = true;
      sessions.delete(streamId);
      chunkCache.clear();
      pendingChunks.clear();
      if (fek) {
        zeroizeBytes(fek);
        fek = null;
      }
      if (activeTransitKey) {
        zeroizeBytes(activeTransitKey);
        activeTransitKey = null;
      }
      if (activeEphPriv) {
        zeroizeBytes(activeEphPriv);
        activeEphPriv = null;
      }
    },
  };

  sessions.set(streamId, session);
  return {
    streamUrl: `/__cloudora_stream/${encodeURIComponent(streamId)}`,
    destroy: session.destroy,
  };
}
