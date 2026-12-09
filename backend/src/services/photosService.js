import crypto from 'crypto';
import { col } from '../db/mongo.js';
import { getIntelligencePrefs } from './intelligence/prefsService.js';
import { listTripsForUser } from './intelligence/tripsService.js';

const PHOTO_VAULT_IDS = new Set(['vault_photos', 'photos', 'image', 'photo']);
const VIDEO_VAULT_IDS = new Set(['vault_videos', 'videos', 'video']);
const DOC_VAULT_IDS = new Set(['vault_documents', 'documents', 'document', 'pdf', 'text']);

export async function getUserDeviceIds(userId) {
  const devCol = await col('devices');
  const devs = await devCol.find({ user_id: userId }).toArray();
  return devs.map((d) => String(d.id)).filter(Boolean);
}

export function buildUserCacheOwnerFilter(userId, userDeviceIds = []) {
  if (Array.isArray(userDeviceIds) && userDeviceIds.length > 0) {
    return { $or: [{ user_id: userId }, { device_id: { $in: userDeviceIds } }] };
  }
  return { user_id: userId };
}

export function inferMediaKind(doc = {}) {
  const explicit = String(doc.media_kind || '').toLowerCase();
  if (explicit === 'photo' || explicit === 'video' || explicit === 'document' || explicit === 'other') {
    return explicit;
  }
  const vid = String(doc.vault_id || doc.mime_category || '').toLowerCase();
  if (PHOTO_VAULT_IDS.has(vid)) return 'photo';
  if (VIDEO_VAULT_IDS.has(vid)) return 'video';
  if (DOC_VAULT_IDS.has(vid)) return 'document';
  if (doc.drive_head_id || doc.video_cache_file_id || doc.video_cache_key || doc.b2_head_key || doc.duration_ms > 0) {
    return 'video';
  }
  if (doc.drive_thumb_id || doc.thumb_pack_drive_id || doc.has_thumbnail) {
    return 'photo';
  }
  const rel = String(doc.relative_path || doc.name || '').toLowerCase();
  if (/\.(jpg|jpeg|png|webp|gif|heic|heif|avif|bmp|svg)$/.test(rel)) return 'photo';
  if (/\.(mp4|mkv|webm|mov|avi|3gp|m4v)$/.test(rel)) return 'video';
  if (/\.(pdf|doc|docx|odt|rtf|txt|md|csv|xlsx|xls|ods|ppt|pptx|odp|json|xml|log|yaml|yml|html|htm|ini|conf)$/.test(rel)) return 'document';
  return 'other';
}

export function sanitizeCaptureDate(rawDate, fallbackDate = new Date()) {
  const now = Date.now();
  const minValid = Date.UTC(1970, 0, 1);
  const maxValid = now + 48 * 3600 * 1000;

  const tryParse = (val) => {
    if (!val) return null;
    const d = val instanceof Date ? val : new Date(val);
    const ms = d.getTime();
    if (!Number.isFinite(ms) || ms < minValid || ms > maxValid) return null;
    return d;
  };

  return tryParse(rawDate) || tryParse(fallbackDate) || new Date();
}

export function extractDateBuckets(dateObj, tzOffsetMinutes = null) {
  const baseMs = dateObj.getTime();
  // Apply client-reported timezone offset if provided, else UTC calendar date
  const shifted =
    Number.isFinite(Number(tzOffsetMinutes)) && Math.abs(Number(tzOffsetMinutes)) <= 840
      ? new Date(baseMs - Number(tzOffsetMinutes) * 60000)
      : dateObj;
  const iso = shifted.toISOString();
  const year = Number(iso.slice(0, 4));
  const month = iso.slice(0, 7); // YYYY-MM
  const day = iso.slice(5, 10); // MM-DD
  return { year, month, day };
}

export function normalizeAssetForTimeline(doc) {
  const taken = sanitizeCaptureDate(doc.taken_at || doc.modified_at || doc.cached_at);
  const uploaded = sanitizeCaptureDate(doc.uploaded_at || doc.cached_at || doc.modified_at, taken);
  const { year, month, day } =
    doc.capture_year && doc.capture_month && doc.capture_day
      ? {
          year: Number(doc.capture_year),
          month: String(doc.capture_month),
          day: String(doc.capture_day),
        }
      : extractDateBuckets(taken, doc.tz_offset_minutes);

  return {
    ...doc,
    media_kind: inferMediaKind(doc),
    taken_at: taken,
    uploaded_at: uploaded,
    capture_year: year,
    capture_month: month,
    capture_day: day,
  };
}

export function dedupKeyForDoc(doc) {
  const h = String(doc.integrity_hash || '').trim();
  if (h) return `hash:${h}`;
  const eid = String(doc.entry_id || '').trim();
  if (eid) return `entry:${eid}`;
  return `id:${doc.id}`;
}

export function deduplicateAssetRows(rows = []) {
  const seen = new Set();
  const out = [];
  for (const r of rows) {
    const key = dedupKeyForDoc(r);
    if (seen.has(key)) continue;
    seen.add(key);
    out.push(r);
  }
  return out;
}

const timelineMonthsCache = new Map();
const MONTHS_CACHE_TTL_MS = 60_000;

export function getCachedTimelineMonths(userId) {
  if (!userId) return null;
  const hit = timelineMonthsCache.get(String(userId));
  if (!hit) return null;
  if (Date.now() > hit.expiresAt) {
    timelineMonthsCache.delete(String(userId));
    return null;
  }
  return hit.data;
}

export function setCachedTimelineMonths(userId, data) {
  if (!userId || !data) return;
  if (timelineMonthsCache.size > 500) {
    const oldest = timelineMonthsCache.keys().next().value;
    if (oldest) timelineMonthsCache.delete(oldest);
  }
  timelineMonthsCache.set(String(userId), {
    data,
    expiresAt: Date.now() + MONTHS_CACHE_TTL_MS,
  });
}

export async function invalidateUserPhotoCaches(userId) {
  if (!userId) return;
  timelineMonthsCache.delete(String(userId));
  try {
    const memCol = await col('memory_cache');
    await memCol.deleteMany({ user_id: userId });
    const yearCol = await col('yearly_summaries');
    await yearCol.deleteMany({ user_id: userId });
  } catch {
    // non-fatal cache invalidation
  }
}

export async function getExcludedEntrySetForUser(userId) {
  const prefsCol = await col('memory_prefs');
  const prefs = (await prefsCol.findOne({ user_id: userId })) || {};
  const excludedCollections = new Set(Array.isArray(prefs.excluded_collection_ids) ? prefs.excluded_collection_ids : []);

  const collectionsCol = await col('collections');
  const excludedFlaggedCols = await collectionsCol
    .find({ user_id: userId, is_excluded_from_memories: true })
    .toArray();
  for (const c of excludedFlaggedCols) {
    excludedCollections.add(c.id);
  }

  const excludedEntryIds = new Set();
  const excludedHashes = new Set();
  if (excludedCollections.size > 0) {
    const itemsCol = await col('collection_items');
    const colItems = await itemsCol
      .find({ user_id: userId, collection_id: { $in: Array.from(excludedCollections) } })
      .toArray();
    for (const item of colItems) {
      if (item.entry_id) excludedEntryIds.add(String(item.entry_id));
    }
    if (excludedEntryIds.size > 0) {
      const cacheCol = await col('file_metadata_cache');
      const matched = await cacheCol
        .find({ user_id: userId, entry_id: { $in: Array.from(excludedEntryIds) } })
        .toArray();
      for (const m of matched) {
        if (m.integrity_hash) excludedHashes.add(String(m.integrity_hash));
      }
    }
  }

  return {
    prefs,
    excludedDates: new Set(Array.isArray(prefs.excluded_dates) ? prefs.excluded_dates : []),
    hiddenMemoryIds: new Set(Array.isArray(prefs.hidden_memory_ids) ? prefs.hidden_memory_ids : []),
    favoriteMemoryIds: new Set(Array.isArray(prefs.favorite_memory_ids) ? prefs.favorite_memory_ids : []),
    excludedEntryIds,
    excludedHashes,
  };
}

function isAssetExcluded(doc, excludedEntryIds, excludedHashes) {
  if (excludedEntryIds.has(String(doc.entry_id))) return true;
  if (doc.integrity_hash && excludedHashes.has(String(doc.integrity_hash))) return true;
  return false;
}

export async function buildMemoriesForUser(userId, { monthDayOverride = null, forceRefresh = false } = {}) {
  const now = new Date();
  const currentYear = now.getUTCFullYear();
  const monthDay = monthDayOverride && /^\d{2}-\d{2}$/.test(monthDayOverride)
    ? monthDayOverride
    : now.toISOString().slice(5, 10);
  const cacheId = `${userId}:memories:${monthDay}`;

  const {
    prefs,
    excludedDates,
    hiddenMemoryIds,
    favoriteMemoryIds,
    excludedEntryIds,
    excludedHashes,
  } = await getExcludedEntrySetForUser(userId);

  if (prefs.disabled) {
    return {
      disabled: true,
      monthDay,
      onThisDay: [],
      monthly: [],
      recentHighlights: [],
      prefs: {
        disabled: true,
        hiddenMemoryIds: Array.from(hiddenMemoryIds),
        favoriteMemoryIds: Array.from(favoriteMemoryIds),
        excludedDates: Array.from(excludedDates),
        excludedCollectionIds: Array.isArray(prefs.excluded_collection_ids) ? prefs.excluded_collection_ids : [],
      },
    };
  }

  const memCol = await col('memory_cache');
  if (!forceRefresh) {
    const cached = await memCol.findOne({ id: cacheId });
    if (cached && cached.expires_at && new Date(cached.expires_at).getTime() > Date.now()) {
      return cached.payload;
    }
  }

  const userDeviceIds = await getUserDeviceIds(userId);
  const ownerFilter = buildUserCacheOwnerFilter(userId, userDeviceIds);

  const cacheCol = await col('file_metadata_cache');
  const rawDocs = await cacheCol
    .find({
      ...ownerFilter,
      is_dir: false,
      is_deleted: { $ne: true },
      is_archived: { $ne: true },
    })
    .sort({ modified_at: -1 })
    .limit(5000)
    .toArray();

  const deduped = deduplicateAssetRows(rawDocs)
    .map(normalizeAssetForTimeline)
    .filter(
      (d) =>
        (d.media_kind === 'photo' || d.media_kind === 'video') &&
        !isAssetExcluded(d, excludedEntryIds, excludedHashes)
    );

  // A. On This Day (matching MM-DD across earlier years)
  const otdByYear = new Map();
  for (const d of deduped) {
    if (d.capture_day !== monthDay) continue;
    if (d.capture_year >= currentYear || d.capture_year > currentYear) continue;
    const dateIso = new Date(d.taken_at).toISOString().slice(0, 10);
    if (excludedDates.has(dateIso) || excludedDates.has(d.capture_month)) continue;
    if (!otdByYear.has(d.capture_year)) otdByYear.set(d.capture_year, []);
    otdByYear.get(d.capture_year).push(d);
  }

  const onThisDay = Array.from(otdByYear.entries())
    .sort((a, b) => b[0] - a[0])
    .map(([year, items]) => {
      const id = `otd:${year}:${monthDay}`;
      return {
        id,
        kind: 'on_this_day',
        title: `${currentYear - year} year${currentYear - year === 1 ? '' : 's'} ago`,
        subtitle: `${year} · ${monthDay}`,
        year,
        yearsAgo: currentYear - year,
        count: items.length,
        isFavorite: favoriteMemoryIds.has(id),
        isHidden: hiddenMemoryIds.has(id),
        coverItem: items[0],
        items: items.slice(0, 30),
      };
    })
    .filter((m) => !m.isHidden);

  // B. Monthly Memories (deterministic grouping by capture_month)
  const byMonth = new Map();
  for (const d of deduped) {
    if (d.capture_year > currentYear) continue;
    if (excludedDates.has(d.capture_month)) continue;
    if (!byMonth.has(d.capture_month)) byMonth.set(d.capture_month, []);
    byMonth.get(d.capture_month).push(d);
  }

  const monthly = Array.from(byMonth.entries())
    .sort((a, b) => (b[0] > a[0] ? 1 : -1))
    .slice(0, 24)
    .map(([monthKey, items]) => {
      const id = `month:${monthKey}`;
      const photoCount = items.filter((i) => i.media_kind === 'photo').length;
      const videoCount = items.filter((i) => i.media_kind === 'video').length;
      const cover = items.find((i) => i.is_favorite) || items[0];
      return {
        id,
        kind: 'monthly',
        month: monthKey,
        title: monthKey,
        photoCount,
        videoCount,
        totalCount: items.length,
        isFavorite: favoriteMemoryIds.has(id),
        isHidden: hiddenMemoryIds.has(id),
        coverItem: cover,
        sampleItems: items.slice(0, 8),
      };
    })
    .filter((m) => !m.isHidden);

  // C. Recent Highlights (ordered by upload timestamp, distinct from capture date)
  const recentHighlights = [...deduped]
    .sort((a, b) => new Date(b.uploaded_at).getTime() - new Date(a.uploaded_at).getTime())
    .slice(0, 18);

  let tripMemories = [];
  try {
    const intPrefs = await getIntelligencePrefs(userId);
    if (intPrefs.enabled && intPrefs.memoriesEnabled && intPrefs.tripsEnabled) {
      const trips = await listTripsForUser(userId);
      tripMemories = trips
        .filter((t) => !t.isDismissed && !hiddenMemoryIds.has(`trip:${t.id}`))
        .slice(0, 8)
        .map((t) => ({
          id: `trip:${t.id}`,
          tripId: t.id,
          kind: 'trip',
          startDate: t.startDate,
          endDate: t.endDate,
          photoCount: t.photoCount,
          videoCount: t.videoCount,
          totalCount: t.totalCount,
          encryptedTripMeta: t.encryptedTripMeta || null,
          confidence: t.confidence,
          status: t.status,
          coverEntryId: t.coverEntryId,
          coverDeviceId: t.coverDeviceId,
        }));
    }
  } catch {
    tripMemories = [];
  }

  const payload = {
    disabled: false,
    monthDay,
    generatedAt: now.toISOString(),
    onThisDay,
    monthly,
    recentHighlights,
    trips: tripMemories,
    prefs: {
      disabled: false,
      hiddenMemoryIds: Array.from(hiddenMemoryIds),
      favoriteMemoryIds: Array.from(favoriteMemoryIds),
      excludedDates: Array.from(excludedDates),
      excludedCollectionIds: Array.isArray(prefs.excluded_collection_ids) ? prefs.excluded_collection_ids : [],
    },
  };

  await memCol.updateOne(
    { id: cacheId },
    {
      $set: {
        id: cacheId,
        user_id: userId,
        month_day: monthDay,
        payload,
        generated_at: now,
        expires_at: new Date(Date.now() + 6 * 3600 * 1000),
      },
    },
    { upsert: true }
  );

  return payload;
}

export async function buildYearlyHighlightsForUser(userId, targetYear, { forceRefresh = false } = {}) {
  const now = new Date();
  const currentYear = now.getUTCFullYear();
  const year = Math.trunc(Number(targetYear) || currentYear);

  if (year > currentYear || year < 1970) {
    const err = new Error('Future or invalid years are not available');
    err.status = 400;
    throw err;
  }

  const summaryId = `${userId}:${year}`;
  const yearCol = await col('yearly_summaries');
  if (!forceRefresh) {
    const cached = await yearCol.findOne({ id: summaryId });
    if (cached && cached.expires_at && new Date(cached.expires_at).getTime() > Date.now()) {
      return cached.summary;
    }
  }

  const { excludedDates, excludedEntryIds, excludedHashes } = await getExcludedEntrySetForUser(userId);
  const userDeviceIds = await getUserDeviceIds(userId);
  const ownerFilter = buildUserCacheOwnerFilter(userId, userDeviceIds);

  const cacheCol = await col('file_metadata_cache');
  const rawDocs = await cacheCol
    .find({
      ...ownerFilter,
      is_dir: false,
      is_deleted: { $ne: true },
      is_archived: { $ne: true },
    })
    .sort({ modified_at: -1 })
    .limit(8000)
    .toArray();

  const allMedia = deduplicateAssetRows(rawDocs)
    .map(normalizeAssetForTimeline)
    .filter((d) => (d.media_kind === 'photo' || d.media_kind === 'video') && d.capture_year <= currentYear);

  const availableYears = Array.from(new Set(allMedia.map((d) => d.capture_year))).sort((a, b) => b - a);
  if (!availableYears.includes(year) && availableYears.length > 0 && year === currentYear) {
    // Allow empty incomplete current year
  }

  let excludedPrivateCount = 0;
  const yearItems = [];
  for (const d of allMedia) {
    if (d.capture_year !== year) continue;
    const dateIso = new Date(d.taken_at).toISOString().slice(0, 10);
    if (isAssetExcluded(d, excludedEntryIds, excludedHashes) || excludedDates.has(dateIso) || excludedDates.has(d.capture_month)) {
      excludedPrivateCount++;
      continue;
    }
    yearItems.push(d);
  }

  const monthBuckets = Array.from({ length: 12 }, (_, idx) => {
    const mStr = `${year}-${String(idx + 1).padStart(2, '0')}`;
    return {
      month: mStr,
      monthIndex: idx + 1,
      photos: 0,
      videos: 0,
      total: 0,
      sampleItems: [],
    };
  });

  const dayCounts = new Map();
  let totalPhotos = 0;
  let totalVideos = 0;

  for (const d of yearItems) {
    const mIdx = Math.max(0, Math.min(11, Number(d.capture_month.slice(5, 7)) - 1));
    const bucket = monthBuckets[mIdx];
    if (d.media_kind === 'video') {
      totalVideos++;
      bucket.videos++;
    } else {
      totalPhotos++;
      bucket.photos++;
    }
    bucket.total++;
    if (bucket.sampleItems.length < 6) bucket.sampleItems.push(d);

    const dayIso = new Date(d.taken_at).toISOString().slice(0, 10);
    dayCounts.set(dayIso, (dayCounts.get(dayIso) || 0) + 1);
  }

  let mostActiveMonth = null;
  for (const b of monthBuckets) {
    if (b.total > 0 && (!mostActiveMonth || b.total > mostActiveMonth.total)) {
      mostActiveMonth = { month: b.month, photos: b.photos, videos: b.videos, total: b.total };
    }
  }

  let mostActiveDay = null;
  for (const [dayIso, count] of dayCounts.entries()) {
    if (!mostActiveDay || count > mostActiveDay.count) {
      mostActiveDay = { date: dayIso, count };
    }
  }

  const favoriteItems = yearItems.filter((d) => d.is_favorite).slice(0, 24);
  const highlightItems = (favoriteItems.length > 0 ? favoriteItems : yearItems).slice(0, 16);

  const summary = {
    year,
    title: `${year} — Your Year in Cloudora`,
    availableYears,
    isIncompleteYear: year === currentYear,
    totalPhotos,
    totalVideos,
    totalItems: yearItems.length,
    uniqueDays: dayCounts.size,
    mostActiveMonth,
    mostActiveDay,
    monthlyDistribution: monthBuckets,
    favoriteItems,
    highlightItems,
    excludedPrivateCount,
    generatedAt: now.toISOString(),
  };

  await yearCol.updateOne(
    { id: summaryId },
    {
      $set: {
        id: summaryId,
        user_id: userId,
        year,
        summary,
        generated_at: now,
        expires_at: new Date(Date.now() + 6 * 3600 * 1000),
      },
    },
    { upsert: true }
  );

  return summary;
}

export function createAlbumId() {
  return crypto.randomUUID();
}
