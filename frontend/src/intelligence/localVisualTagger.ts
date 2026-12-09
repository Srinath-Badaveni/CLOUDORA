import { FileEntry, VisualCategory } from '../types';
import { getCachedVisualTags, putCachedVisualTags } from '../utils/localMediaCache';

/**
 * Lightweight on-device visual category heuristic analyzer.
 * Runs exclusively inside browser Canvas on existing cached thumbnails.
 * Zero external uploads; zero face recognition.
 */
export async function classifyImageBlobLocally(
  entry: FileEntry,
  blob?: Blob | null
): Promise<VisualCategory[]> {
  const tags = new Set<VisualCategory>();
  const name = `${entry.name || ''} ${entry.relativePath || ''}`.toLowerCase();

  if (entry.isScreenshot || /screenshot|screen_shot|scr_/i.test(name)) {
    tags.add('screenshots');
  }
  if (entry.mediaKind === 'document' || /\.(pdf|docx?|txt|csv|xlsx?|pptx?)$/i.test(name)) {
    tags.add('documents');
  }

  // Aspect ratio heuristics for screenshots / receipts
  if (entry.width && entry.height && entry.width > 0 && entry.height > 0) {
    const ratio = entry.height / entry.width;
    if (ratio >= 1.95 && entry.width <= 1600) {
      tags.add('screenshots');
    }
  }

  if (!blob || typeof createImageBitmap !== 'function' || typeof document === 'undefined') {
    return Array.from(tags);
  }

  try {
    const bmp = await createImageBitmap(blob);
    const w = 48;
    const h = 48;
    const canvas = document.createElement('canvas');
    canvas.width = w;
    canvas.height = h;
    const ctx = canvas.getContext('2d', { willReadFrequently: true });
    if (!ctx) {
      bmp.close();
      return Array.from(tags);
    }
    ctx.drawImage(bmp, 0, 0, w, h);
    bmp.close();

    const data = ctx.getImageData(0, 0, w, h).data;
    let blueSkyTop = 0;
    let warmSunBand = 0;
    let greenRatio = 0;
    let sandTone = 0;
    let brightDocument = 0;
    let warmCenter = 0;
    let edgeHits = 0;

    const totalPixels = w * h;
    for (let y = 0; y < h; y++) {
      for (let x = 0; x < w; x++) {
        const idx = (y * w + x) * 4;
        const r = data[idx];
        const g = data[idx + 1];
        const b = data[idx + 2];

        const maxC = Math.max(r, g, b);
        const minC = Math.min(r, g, b);
        const sat = maxC === 0 ? 0 : (maxC - minC) / maxC;

        if (y < h * 0.45 && b > r + 25 && b > g + 10) blueSkyTop++;
        if (y < h * 0.65 && r > 180 && g > 85 && g < 185 && b < 130) warmSunBand++;
        if (g > r + 15 && g > b + 15 && sat > 0.2) greenRatio++;
        if (y > h * 0.45 && r > 170 && g > 145 && b < 140 && Math.abs(r - g) < 40) sandTone++;
        if (r > 220 && g > 220 && b > 220 && sat < 0.1) brightDocument++;
        if (x > w * 0.25 && x < w * 0.75 && y > h * 0.25 && y < h * 0.75 && r > 150 && g > 90 && b < 110) {
          warmCenter++;
        }
        if (x > 0) {
          const prevIdx = idx - 4;
          const diff =
            Math.abs(r - data[prevIdx]) +
            Math.abs(g - data[prevIdx + 1]) +
            Math.abs(b - data[prevIdx + 2]);
          if (diff > 90) edgeHits++;
        }
      }
    }

    const pct = (n: number) => n / totalPixels;

    if (pct(brightDocument) > 0.52 && pct(edgeHits) > 0.08) tags.add('documents');
    if (pct(warmSunBand) > 0.22) tags.add('sunsets');
    if (pct(blueSkyTop) > 0.14 && pct(sandTone) > 0.12) tags.add('beaches');
    if (pct(greenRatio) > 0.22) tags.add('nature');
    if (pct(blueSkyTop) > 0.16 && pct(greenRatio) < 0.12 && pct(edgeHits) > 0.14) tags.add('buildings');
    if (pct(blueSkyTop) > 0.15 && pct(sandTone) < 0.06 && pct(brightDocument) < 0.2) tags.add('mountains');
    if (pct(warmCenter) > 0.26 && pct(blueSkyTop) < 0.05) tags.add('food');
  } catch {
    // Ignore decode errors on videos/corrupt blobs
  }

  return Array.from(tags);
}

export async function getOrComputeLocalVisualTags(
  entries: FileEntry[],
  loadThumbBlob?: (entry: FileEntry) => Promise<Blob | null>,
  maxBatch = 60
): Promise<Record<string, VisualCategory[]>> {
  const out: Record<string, VisualCategory[]> = {};
  let computed = 0;

  for (const entry of entries) {
    const id = entry.entryId || entry.relativePath;
    if (!id) continue;
    const cached = await getCachedVisualTags(id);
    if (cached) {
      out[id] = cached as VisualCategory[];
      continue;
    }
    if (computed >= maxBatch) {
      out[id] = await classifyImageBlobLocally(entry, null);
      continue;
    }
    computed += 1;
    const blob = loadThumbBlob ? await loadThumbBlob(entry).catch(() => null) : null;
    const tags = await classifyImageBlobLocally(entry, blob);
    out[id] = tags;
    await putCachedVisualTags(id, tags);
  }

  return out;
}
