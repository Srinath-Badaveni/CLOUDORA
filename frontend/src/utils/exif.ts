export interface ExtractedPhotoMeta {
  takenAt?: string;
  width?: number;
  height?: number;
  cameraMake?: string;
  cameraModel?: string;
  gpsLat?: number;
  gpsLon?: number;
  locationLabel?: string;
  isScreenshot: boolean;
  blurDataUrl?: string;
}

function readAscii(view: DataView, start: number, len: number): string {
  let out = '';
  for (let i = 0; i < len && start + i < view.byteLength; i++) {
    const ch = view.getUint8(start + i);
    if (ch === 0) break;
    out += String.fromCharCode(ch);
  }
  return out.trim();
}

function parseExifDateString(raw: string, offsetStr?: string): string | undefined {
  // EXIF format: "YYYY:MM:DD HH:MM:SS"
  const m = raw.match(/^(\d{4}):(\d{2}):(\d{2})[ T](\d{2}):(\d{2}):(\d{2})/);
  if (!m) return undefined;
  const [, y, mo, d, h, mi, s] = m;
  const tz = offsetStr && /^[+-]\d{2}:\d{2}$/.test(offsetStr.trim()) ? offsetStr.trim() : 'Z';
  const iso = `${y}-${mo}-${d}T${h}:${mi}:${s}${tz}`;
  const dt = new Date(iso);
  const ms = dt.getTime();
  if (!Number.isFinite(ms)) return undefined;
  const minValid = Date.UTC(1970, 0, 1);
  const maxValid = Date.now() + 48 * 3600 * 1000;
  if (ms < minValid || ms > maxValid) return undefined;
  return dt.toISOString();
}

function readRational(view: DataView, offset: number, littleEndian: boolean): number {
  if (offset + 8 > view.byteLength) return 0;
  const num = view.getUint32(offset, littleEndian);
  const den = view.getUint32(offset + 4, littleEndian);
  return den === 0 ? 0 : num / den;
}

function readGpsCoord(view: DataView, valueOffset: number, littleEndian: boolean, ref: string): number | undefined {
  if (valueOffset + 24 > view.byteLength) return undefined;
  const deg = readRational(view, valueOffset, littleEndian);
  const min = readRational(view, valueOffset + 8, littleEndian);
  const sec = readRational(view, valueOffset + 16, littleEndian);
  if (!Number.isFinite(deg) || !Number.isFinite(min) || !Number.isFinite(sec)) return undefined;
  let val = deg + min / 60 + sec / 3600;
  if (ref === 'S' || ref === 'W') val = -val;
  if (val < -180 || val > 180 || val === 0) return undefined;
  return Math.round(val * 100000) / 100000;
}

function parseIfdEntries(
  view: DataView,
  tiffStart: number,
  ifdOffset: number,
  littleEndian: boolean
): Array<{ tag: number; type: number; count: number; valueOffset: number; rawVal: number }> {
  const base = tiffStart + ifdOffset;
  if (base + 2 > view.byteLength) return [];
  const count = view.getUint16(base, littleEndian);
  const out = [];
  for (let i = 0; i < count; i++) {
    const entryOff = base + 2 + i * 12;
    if (entryOff + 12 > view.byteLength) break;
    const tag = view.getUint16(entryOff, littleEndian);
    const type = view.getUint16(entryOff + 2, littleEndian);
    const valCount = view.getUint32(entryOff + 4, littleEndian);
    const typeBytes = type === 1 || type === 2 || type === 7 ? 1 : type === 3 ? 2 : type === 4 ? 4 : type === 5 ? 8 : 1;
    const totalBytes = valCount * typeBytes;
    const rawVal =
      type === 3
        ? view.getUint16(entryOff + 8, littleEndian)
        : view.getUint32(entryOff + 8, littleEndian);
    const valueOffset = totalBytes <= 4 ? entryOff + 8 : tiffStart + view.getUint32(entryOff + 8, littleEndian);
    out.push({ tag, type, count: valCount, valueOffset, rawVal });
  }
  return out;
}

export function parseJpegExifFromSlice(buf: ArrayBuffer): Partial<ExtractedPhotoMeta> {
  const view = new DataView(buf);
  if (view.byteLength < 12 || view.getUint16(0, false) !== 0xffd8) return {};

  let offset = 2;
  while (offset + 4 < view.byteLength) {
    const marker = view.getUint16(offset, false);
    if (marker === 0xffe1) {
      const length = view.getUint16(offset + 2, false);
      const exifHeader = readAscii(view, offset + 4, 6);
      if (exifHeader === 'Exif') {
        const tiffStart = offset + 10;
        if (tiffStart + 8 > view.byteLength) break;
        const endianMark = view.getUint16(tiffStart, false);
        const le = endianMark === 0x4949;
        if (!le && endianMark !== 0x4d4d) break;
        const firstIfd = view.getUint32(tiffStart + 4, le);
        const ifd0 = parseIfdEntries(view, tiffStart, firstIfd, le);

        let cameraMake: string | undefined;
        let cameraModel: string | undefined;
        let exifIfdPtr = 0;
        let gpsIfdPtr = 0;
        let modifyDateRaw: string | undefined;

        for (const e of ifd0) {
          if (e.tag === 0x010f) cameraMake = readAscii(view, e.valueOffset, e.count);
          if (e.tag === 0x0110) cameraModel = readAscii(view, e.valueOffset, e.count);
          if (e.tag === 0x0132) modifyDateRaw = readAscii(view, e.valueOffset, e.count);
          if (e.tag === 0x8769) exifIfdPtr = e.rawVal;
          if (e.tag === 0x8825) gpsIfdPtr = e.rawVal;
        }

        let dateOrigRaw: string | undefined;
        let offsetOrigRaw: string | undefined;
        let width: number | undefined;
        let height: number | undefined;

        if (exifIfdPtr > 0) {
          for (const e of parseIfdEntries(view, tiffStart, exifIfdPtr, le)) {
            if (e.tag === 0x9003 || e.tag === 0x9004) {
              if (!dateOrigRaw || e.tag === 0x9003) dateOrigRaw = readAscii(view, e.valueOffset, e.count);
            }
            if (e.tag === 0x9011) offsetOrigRaw = readAscii(view, e.valueOffset, e.count);
            if (e.tag === 0xa002 && e.rawVal > 0) width = e.rawVal;
            if (e.tag === 0xa003 && e.rawVal > 0) height = e.rawVal;
          }
        }

        let gpsLat: number | undefined;
        let gpsLon: number | undefined;
        if (gpsIfdPtr > 0) {
          let latRef = 'N';
          let lonRef = 'E';
          let latOff = 0;
          let lonOff = 0;
          for (const e of parseIfdEntries(view, tiffStart, gpsIfdPtr, le)) {
            if (e.tag === 1) latRef = readAscii(view, e.valueOffset, e.count).toUpperCase() || 'N';
            if (e.tag === 2) latOff = e.valueOffset;
            if (e.tag === 3) lonRef = readAscii(view, e.valueOffset, e.count).toUpperCase() || 'E';
            if (e.tag === 4) lonOff = e.valueOffset;
          }
          if (latOff > 0) gpsLat = readGpsCoord(view, latOff, le, latRef);
          if (lonOff > 0) gpsLon = readGpsCoord(view, lonOff, le, lonRef);
        }

        const takenAt = parseExifDateString(dateOrigRaw || modifyDateRaw || '', offsetOrigRaw);
        const locationLabel =
          gpsLat !== undefined && gpsLon !== undefined
            ? `${gpsLat.toFixed(2)}, ${gpsLon.toFixed(2)}`
            : undefined;

        return {
          takenAt,
          width,
          height,
          cameraMake: cameraMake || undefined,
          cameraModel: cameraModel || undefined,
          gpsLat,
          gpsLon,
          locationLabel,
        };
      }
      offset += 2 + length;
    } else if ((marker & 0xff00) !== 0xff00) {
      break;
    } else if (marker === 0xffda || marker === 0xffd9) {
      break;
    } else {
      const len = view.getUint16(offset + 2, false);
      if (len < 2) break;
      offset += 2 + len;
    }
  }
  return {};
}

export function detectScreenshotHeuristic(fileName: string): boolean {
  const lower = fileName.toLowerCase();
  return /^(screenshot|screen[-_ ]?shot|screencap|screenrecording|capture)/.test(lower) || lower.includes('screenshot');
}

export async function generateBlurAndGridThumb(
  file: File
): Promise<{ width: number; height: number; blurDataUrl?: string; thumbBytes?: Uint8Array }> {
  return new Promise((resolve) => {
    const url = URL.createObjectURL(file);
    const img = new Image();
    img.onload = async () => {
      try {
        const w = img.naturalWidth || 0;
        const h = img.naturalHeight || 0;

        // 1. Tiny 20px blur placeholder stored inside encryptedMeta (~300 bytes)
        const blurCanvas = document.createElement('canvas');
        const bScale = 20 / Math.max(w || 1, h || 1);
        blurCanvas.width = Math.max(8, Math.round(w * bScale));
        blurCanvas.height = Math.max(8, Math.round(h * bScale));
        const bCtx = blurCanvas.getContext('2d');
        bCtx?.drawImage(img, 0, 0, blurCanvas.width, blurCanvas.height);
        const blurDataUrl = blurCanvas.toDataURL('image/webp', 0.4) || blurCanvas.toDataURL('image/jpeg', 0.4);

        // 2. Crisp 280px WebP (with JPEG fallback) thumbnail for encrypted thumb vault
        const maxDim = 280;
        const scale = Math.min(1, maxDim / Math.max(w || 1, h || 1));
        const tCanvas = document.createElement('canvas');
        tCanvas.width = Math.max(1, Math.round(w * scale));
        tCanvas.height = Math.max(1, Math.round(h * scale));
        const tCtx = tCanvas.getContext('2d');
        tCtx?.drawImage(img, 0, 0, tCanvas.width, tCanvas.height);

        const blob: Blob | null = await new Promise((res) => {
          tCanvas.toBlob(
            (b) => {
              if (b) return res(b);
              tCanvas.toBlob((jb) => res(jb), 'image/jpeg', 0.78);
            },
            'image/webp',
            0.78
          );
        });
        const thumbBytes = blob ? new Uint8Array(await blob.arrayBuffer()) : undefined;
        URL.revokeObjectURL(url);
        resolve({ width: w, height: h, blurDataUrl, thumbBytes });
      } catch {
        URL.revokeObjectURL(url);
        resolve({ width: 0, height: 0 });
      }
    };
    img.onerror = () => {
      URL.revokeObjectURL(url);
      resolve({ width: 0, height: 0 });
    };
    img.src = url;
  });
}

export async function extractPhotoUploadMetadata(file: File): Promise<ExtractedPhotoMeta & { thumbBytes?: Uint8Array }> {
  const isScreenshot = detectScreenshotHeuristic(file.name);
  const lower = file.name.toLowerCase();
  const isImage = file.type.startsWith('image/') || /\.(jpg|jpeg|png|webp|gif|heic|heif|avif|bmp)$/.test(lower);
  if (!isImage) {
    return { isScreenshot };
  }
  const headBuf = await file.slice(0, 128 * 1024).arrayBuffer().catch(() => null);
  const exif = headBuf ? parseJpegExifFromSlice(headBuf) : {};
  const visual = await generateBlurAndGridThumb(file);
  return {
    ...exif,
    width: exif.width || visual.width || undefined,
    height: exif.height || visual.height || undefined,
    blurDataUrl: visual.blurDataUrl,
    thumbBytes: visual.thumbBytes,
    isScreenshot,
  };
}
