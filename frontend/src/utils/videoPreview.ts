export const PREVIEW_CLIP_DURATION_MS = 60_000;

export interface VideoProbeResult {
  durationMs: number;
  width: number;
  height: number;
  thumbnailBytes: Uint8Array | null;
}

export async function probeVideoAndThumb(file: File): Promise<VideoProbeResult> {
  const url = URL.createObjectURL(file);
  const video = document.createElement('video');
  video.preload = 'metadata';
  video.muted = true;
  video.playsInline = true;
  video.src = url;

  try {
    await new Promise<void>((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('Video metadata timeout')), 8000);
      video.onloadedmetadata = () => {
        clearTimeout(timer);
        resolve();
      };
      video.onerror = () => {
        clearTimeout(timer);
        reject(new Error('Unsupported video metadata'));
      };
    });

    const durationMs = Number.isFinite(video.duration) && video.duration > 0 ? Math.round(video.duration * 1000) : 0;
    const width = video.videoWidth || 0;
    const height = video.videoHeight || 0;

    let thumbnailBytes: Uint8Array | null = null;
    if (width > 0 && height > 0) {
      try {
        const seekSec = durationMs > 0 ? Math.min(1, (durationMs / 1000) * 0.5) : 0;
        if (seekSec > 0) {
          await new Promise<void>((resolve) => {
            const t = setTimeout(resolve, 2500);
            video.onseeked = () => {
              clearTimeout(t);
              resolve();
            };
            video.currentTime = seekSec;
          });
        }
        const maxDim = 240;
        const ratio = Math.min(1, maxDim / Math.max(width, height));
        const cw = Math.max(1, Math.round(width * ratio));
        const ch = Math.max(1, Math.round(height * ratio));
        const canvas = document.createElement('canvas');
        canvas.width = cw;
        canvas.height = ch;
        const ctx = canvas.getContext('2d');
        if (ctx) {
          ctx.drawImage(video, 0, 0, cw, ch);
          const blob = await new Promise<Blob | null>((r) => canvas.toBlob(r, 'image/jpeg', 0.72));
          if (blob) {
            thumbnailBytes = new Uint8Array(await blob.arrayBuffer());
          }
        }
      } catch {
        // non-critical thumbnail extraction failure
      }
    }

    return { durationMs, width, height, thumbnailBytes };
  } catch {
    return { durationMs: 0, width: 0, height: 0, thumbnailBytes: null };
  } finally {
    URL.revokeObjectURL(url);
  }
}

/**
 * Encodes (chunkIndex, cipherBytes) pairs into the exact .ht.clde2 binary bundle format
 * shared with the Android client: [count:int32BE, (idx:int32BE, len:int32BE, bytes)...].
 */
export function encodeHeadTailBundle(items: Array<{ index: number; bytes: Uint8Array }>): Uint8Array {
  let total = 4;
  for (const it of items) {
    total += 8 + it.bytes.length;
  }
  const out = new Uint8Array(total);
  const view = new DataView(out.buffer);
  view.setInt32(0, items.length, false);
  let pos = 4;
  for (const it of items) {
    view.setInt32(pos, it.index, false);
    view.setInt32(pos + 4, it.bytes.length, false);
    out.set(it.bytes, pos + 8);
    pos += 8 + it.bytes.length;
  }
  return out;
}

/**
 * Decodes a .ht.clde2 binary bundle into a map of chunkIndex -> ciphertext bytes.
 */
export function decodeHeadTailBundle(buf: Uint8Array): Map<number, Uint8Array> {
  const map = new Map<number, Uint8Array>();
  if (buf.length < 4) return map;
  const view = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
  const count = view.getInt32(0, false);
  let pos = 4;
  for (let i = 0; i < count && pos + 8 <= buf.length; i += 1) {
    const idx = view.getInt32(pos, false);
    const len = view.getInt32(pos + 4, false);
    pos += 8;
    if (len < 0 || pos + len > buf.length) break;
    map.set(idx, buf.subarray(pos, pos + len));
    pos += len;
  }
  return map;
}

export function inferVideoMime(name: string): string {
  const ext = name.split('.').pop()?.toLowerCase() || '';
  if (ext === 'webm') return 'video/webm';
  if (ext === 'mov') return 'video/quicktime';
  if (ext === 'mkv') return 'video/x-matroska';
  return 'video/mp4';
}
