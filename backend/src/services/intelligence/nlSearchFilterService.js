import { col } from '../../db/mongo.js';
import {
  buildUserCacheOwnerFilter,
  deduplicateAssetRows,
  normalizeAssetForTimeline,
} from '../photosService.js';
import { mapCacheRowToDto } from '../../routes/files.js';
import { isDeviceConnected } from '../../ws/agentHub.js';

/**
 * Executes fast zero-knowledge metadata facet queries against file_metadata_cache.
 * Plaintext text matching (names, GPS locations, visual tags) runs client-side after decryption;
 * this endpoint accelerates server-verifiable facets (media type, backup state, size, dates, screenshots).
 */
export async function searchMetadataFacets(
  userId,
  {
    kind = 'all', // all | photo | video | document | media
    backupState = 'all', // all | unbacked_only | backed_up
    fromDate = '',
    toDate = '',
    year = '',
    monthDay = '', // MM-DD (e.g., "on this day last year")
    isScreenshot = '',
    isFavorite = '',
    minDurationMs = '',
    sortBy = 'taken_desc', // taken_desc | uploaded_desc | size_desc | taken_asc
    limit = 120,
    offset = 0,
  } = {}
) {
  const uid = String(userId);
  const devsCol = await col('devices');
  const devs = await devsCol.find({ user_id: uid }).toArray();
  const deviceOnlineMap = new Map(devs.map((d) => [d.id, isDeviceConnected(d.id) || d.status === 'online']));
  const ownerFilter = buildUserCacheOwnerFilter(
    uid,
    devs.map((d) => String(d.id))
  );

  const filter = {
    ...ownerFilter,
    is_dir: false,
    is_thumb_pack: { $ne: true },
    parent_id: { $ne: '__system' },
    is_deleted: { $ne: true },
    ...(String(isFavorite) === 'true' ? { is_favorite: true } : {}),
    ...(String(isScreenshot) === 'true' ? { is_screenshot: true } : {}),
    ...(year && Number.isFinite(Number(year)) ? { capture_year: Number(year) } : {}),
    ...(monthDay && /^\d{2}-\d{2}$/.test(String(monthDay)) ? { capture_day: String(monthDay) } : {}),
  };

  const dbSort =
    sortBy === 'size_desc'
      ? { size: -1, taken_at: -1 }
      : sortBy === 'uploaded_desc'
      ? { uploaded_at: -1, cached_at: -1 }
      : sortBy === 'taken_asc'
      ? { taken_at: 1 }
      : { taken_at: -1, modified_at: -1 };

  const safeLimit = Math.min(400, Math.max(1, Number(limit) || 120));
  const safeOffset = Math.max(0, Number(offset) || 0);

  const cacheCol = await col('file_metadata_cache');
  const rawRows = await cacheCol.find(filter).sort(dbSort).limit(4000).toArray();

  let items = deduplicateAssetRows(rawRows).map(normalizeAssetForTimeline);

  if (kind && kind !== 'all') {
    const k = String(kind).toLowerCase();
    items = items.filter((d) => {
      if (k === 'media') return d.media_kind === 'photo' || d.media_kind === 'video';
      return d.media_kind === k;
    });
  }

  if (backupState === 'unbacked_only') {
    items = items.filter(
      (d) =>
        !(d.drive_file_id && d.storage_backend !== 'staged') &&
        !d.cloud_cache_key &&
        !d.filebase_object_key &&
        !d.video_cache_file_id &&
        !d.drive_head_id &&
        !d.video_cache_key
    );
  } else if (backupState === 'backed_up') {
    items = items.filter((d) =>
      Boolean(
        (d.drive_file_id && d.storage_backend !== 'staged') ||
          d.cloud_cache_key ||
          d.filebase_object_key ||
          d.video_cache_file_id ||
          d.drive_head_id
      )
    );
  }

  if (fromDate) {
    const ms = new Date(String(fromDate)).getTime();
    if (Number.isFinite(ms)) items = items.filter((d) => new Date(d.taken_at).getTime() >= ms);
  }
  if (toDate) {
    const ms = new Date(String(toDate)).getTime();
    if (Number.isFinite(ms)) items = items.filter((d) => new Date(d.taken_at).getTime() <= ms);
  }
  if (Number(minDurationMs) > 0) {
    const minMs = Number(minDurationMs);
    items = items.filter((d) => Number(d.duration_ms || 0) >= minMs);
  }

  items.sort((a, b) => {
    if (sortBy === 'size_desc') return Number(b.plain_size || b.size || 0) - Number(a.plain_size || a.size || 0);
    if (sortBy === 'uploaded_desc') return new Date(b.uploaded_at).getTime() - new Date(a.uploaded_at).getTime();
    if (sortBy === 'taken_asc') return new Date(a.taken_at).getTime() - new Date(b.taken_at).getTime();
    return new Date(b.taken_at).getTime() - new Date(a.taken_at).getTime();
  });

  const total = items.length;
  const paged = items.slice(safeOffset, safeOffset + safeLimit);
  return {
    items: paged.map((d) => ({
      ...mapCacheRowToDto(d, Boolean(deviceOnlineMap.get(d.device_id))),
      mediaKind: d.media_kind,
      takenAt: new Date(d.taken_at).toISOString(),
      uploadedAt: new Date(d.uploaded_at).toISOString(),
    })),
    total,
    hasMore: safeOffset + paged.length < total,
  };
}
