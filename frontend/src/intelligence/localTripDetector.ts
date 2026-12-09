import { decryptMetadata, encryptMetadata } from '../crypto/e2ee';
import { DetectedTripDto, FileEntry } from '../types';

const DAY_MS = 86400_000;

function haversineKm(lat1: number, lon1: number, lat2: number, lon2: number): number {
  const R = 6371;
  const toRad = (deg: number) => (deg * Math.PI) / 180;
  const dLat = toRad(lat2 - lat1);
  const dLon = toRad(lon2 - lon1);
  const a =
    Math.sin(dLat / 2) * Math.sin(dLat / 2) +
    Math.cos(toRad(lat1)) * Math.cos(toRad(lat2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
  return R * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
}

function getMedianHomeCoords(entries: FileEntry[]): { lat: number; lon: number } | null {
  const geotagged = entries.filter(
    (e) => Number.isFinite(e.gpsLat) && Number.isFinite(e.gpsLon)
  );
  if (geotagged.length < 5) return null;
  const lats = geotagged.map((e) => Number(e.gpsLat)).sort((a, b) => a - b);
  const lons = geotagged.map((e) => Number(e.gpsLon)).sort((a, b) => a - b);
  const mid = Math.floor(geotagged.length / 2);
  return { lat: lats[mid], lon: lons[mid] };
}

function pickTopDestinationLabel(cluster: FileEntry[]): string {
  const counts = new Map<string, number>();
  for (const item of cluster) {
    const label = String(item.locationLabel || '').trim();
    if (!label) continue;
    counts.set(label, (counts.get(label) || 0) + 1);
  }
  let best = '';
  let bestCount = 0;
  for (const [label, c] of counts.entries()) {
    if (c > bestCount) {
      best = label;
      bestCount = c;
    }
  }
  return best;
}

/**
 * Detects trips entirely on-device from decrypted timestamps and optional GPS EXIF.
 * Never fabricates destination names; encrypts any discovered trip title/destination using VRK.
 */
export async function detectAndEncryptTripsLocally(
  entries: FileEntry[],
  vrk: Uint8Array | null,
  options: { useLocation?: boolean } = {}
): Promise<Array<Partial<DetectedTripDto> & { id: string }>> {
  const media = entries
    .filter((e) => !e.isDir && (e.mediaKind === 'photo' || e.mediaKind === 'video' || !e.mediaKind))
    .map((e) => {
      const ts = new Date(e.takenAt || e.modifiedAt || '').getTime();
      return { entry: e, ts };
    })
    .filter((x) => Number.isFinite(x.ts) && x.ts > 0)
    .sort((a, b) => a.ts - b.ts);

  if (media.length < 4) return [];

  const home = options.useLocation ? getMedianHomeCoords(entries) : null;
  const clusters: Array<{ items: Array<{ entry: FileEntry; ts: number }> }> = [];
  let current: Array<{ entry: FileEntry; ts: number }> = [];

  for (const item of media) {
    if (current.length === 0) {
      current.push(item);
      continue;
    }
    const prev = current[current.length - 1];
    const gapHours = (item.ts - prev.ts) / 3600_000;

    let geoJump = false;
    if (
      options.useLocation &&
      Number.isFinite(item.entry.gpsLat) &&
      Number.isFinite(item.entry.gpsLon) &&
      Number.isFinite(prev.entry.gpsLat) &&
      Number.isFinite(prev.entry.gpsLon)
    ) {
      const km = haversineKm(
        Number(prev.entry.gpsLat),
        Number(prev.entry.gpsLon),
        Number(item.entry.gpsLat),
        Number(item.entry.gpsLon)
      );
      if (km > 65) geoJump = true;
    }

    if (gapHours > 36 || geoJump) {
      clusters.push({ items: current });
      current = [item];
    } else {
      current.push(item);
    }
  }
  if (current.length > 0) clusters.push({ items: current });

  const results: Array<Partial<DetectedTripDto> & { id: string }> = [];

  for (let idx = 0; idx < clusters.length; idx++) {
    const items = clusters[idx].items;
    const startTs = items[0].ts;
    const endTs = items[items.length - 1].ts;
    const spanDays = (endTs - startTs) / DAY_MS;

    const prevEndTs = idx > 0 ? clusters[idx - 1].items[clusters[idx - 1].items.length - 1].ts : 0;
    const nextStartTs = idx + 1 < clusters.length ? clusters[idx + 1].items[0].ts : Infinity;
    const isolatedGapHours = Math.min(
      prevEndTs ? (startTs - prevEndTs) / 3600_000 : 72,
      Number.isFinite(nextStartTs) ? (nextStartTs - endTs) / 3600_000 : 72
    );

    const awayFromHomeCount =
      options.useLocation && home
        ? items.filter((x) => {
            if (!Number.isFinite(x.entry.gpsLat) || !Number.isFinite(x.entry.gpsLon)) return false;
            return haversineKm(home.lat, home.lon, Number(x.entry.gpsLat), Number(x.entry.gpsLon)) >= 35;
          }).length
        : 0;

    const qualifiesByGeo = awayFromHomeCount >= 3 && items.length >= 4;
    const qualifiesByTemporal =
      items.length >= 6 &&
      isolatedGapHours >= 24 &&
      (spanDays >= 1 || items.length >= 12);

    if (!qualifiesByGeo && !qualifiesByTemporal) continue;

    const entryIds = items.map((x) => x.entry.entryId || '').filter(Boolean);
    if (entryIds.length === 0) continue;

    const startDate = new Date(startTs).toISOString();
    const endDate = new Date(endTs).toISOString();
    const id = `trip_${startDate.slice(0, 10)}_${endDate.slice(0, 10)}_${entryIds[0].slice(0, 8)}`;

    const destination = options.useLocation ? pickTopDestinationLabel(items.map((x) => x.entry)) : '';
    const dateLabel =
      startDate.slice(0, 10) === endDate.slice(0, 10)
        ? startDate.slice(0, 10)
        : `${startDate.slice(0, 10)} – ${endDate.slice(0, 10)}`;
    const title = destination ? `Trip to ${destination}` : `Trip · ${dateLabel}`;

    const photoCount = items.filter((x) => x.entry.mediaKind !== 'video').length;
    const videoCount = items.filter((x) => x.entry.mediaKind === 'video').length;
    const confidence = Number(
      Math.min(0.96, (qualifiesByGeo ? 0.65 : 0.48) + Math.min(0.28, items.length * 0.015)).toFixed(2)
    );

    let encryptedTripMeta: string | null = null;
    if (vrk) {
      try {
        encryptedTripMeta = await encryptMetadata(
          vrk,
          {
            name: title,
            parentPath: '/trips',
            relativePath: destination,
            mimeCategory: 'trip',
            size: entryIds.length,
            modifiedAt: endDate,
            locationLabel: destination || undefined,
          },
          `trip:${id}`
        );
      } catch {
        encryptedTripMeta = null;
      }
    }

    const cover = items.find((x) => x.entry.isFavorite)?.entry || items[0].entry;
    results.push({
      id,
      startDate,
      endDate,
      photoCount,
      videoCount,
      totalCount: entryIds.length,
      entryIds,
      encryptedTripMeta,
      confidence,
      coverEntryId: cover.entryId || null,
      coverDeviceId: cover.deviceId || null,
      title,
      destination,
    });
  }

  return results.sort((a, b) => String(b.startDate || '').localeCompare(String(a.startDate || '')));
}

export async function decryptTripMetaList(
  trips: DetectedTripDto[],
  vrk: Uint8Array | null
): Promise<DetectedTripDto[]> {
  if (!vrk) return trips;
  return Promise.all(
    trips.map(async (trip) => {
      if (!trip.encryptedTripMeta) return trip;
      try {
        const meta = await decryptMetadata(vrk, trip.encryptedTripMeta, `trip:${trip.id}`);
        return {
          ...trip,
          title: meta.name || trip.title,
          destination: meta.locationLabel || meta.relativePath || trip.destination,
        };
      } catch {
        return trip;
      }
    })
  );
}

export async function encryptTripLabel(
  vrk: Uint8Array,
  tripId: string,
  title: string,
  destination = ''
): Promise<string> {
  return encryptMetadata(
    vrk,
    {
      name: title,
      parentPath: '/trips',
      relativePath: destination,
      mimeCategory: 'trip',
      size: 0,
      modifiedAt: new Date().toISOString(),
      locationLabel: destination || undefined,
    },
    `trip:${tripId}`
  );
}
