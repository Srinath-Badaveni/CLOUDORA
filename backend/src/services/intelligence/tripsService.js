import crypto from 'crypto';
import { col } from '../../db/mongo.js';
import {
  buildUserCacheOwnerFilter,
  deduplicateAssetRows,
  getUserDeviceIds,
  normalizeAssetForTimeline,
} from '../photosService.js';
import { mapCacheRowToDto } from '../../routes/files.js';
import { getIntelligencePrefs } from './prefsService.js';
import { isDeviceConnected } from '../../ws/agentHub.js';

function formatTripDto(doc) {
  return {
    id: doc.id,
    startDate: doc.start_date ? new Date(doc.start_date).toISOString() : null,
    endDate: doc.end_date ? new Date(doc.end_date).toISOString() : null,
    photoCount: Number(doc.photo_count || 0),
    videoCount: Number(doc.video_count || 0),
    totalCount: Number(doc.photo_count || 0) + Number(doc.video_count || 0),
    coverEntryId: doc.cover_entry_id || null,
    entryIds: Array.isArray(doc.entry_ids) ? doc.entry_ids : [],
    confidence: Number(doc.confidence || 0.5),
    hasLocation: Boolean(doc.has_location),
    status: doc.status || 'suggested', // 'suggested' | 'confirmed' | 'dismissed'
    source: doc.source || 'temporal', // 'client_gps' | 'temporal' | 'manual'
    encryptedTripMeta: doc.encrypted_trip_meta || null,
    updatedAt: doc.updated_at ? new Date(doc.updated_at).toISOString() : null,
  };
}

/**
 * Fallback zero-knowledge temporal trip clustering when GPS is disabled/unavailable.
 * Requires >= 6 photos/videos inside a <= 7-day burst separated from adjacent captures by >= 24 hours,
 * and spanning at least 2 distinct calendar days or >= 10 items on a multi-hour excursion.
 */
async function ensureTemporalTripsDetected(userId) {
  const uid = String(userId);
  const prefs = await getIntelligencePrefs(uid);
  if (!prefs.enabled || !prefs.tripsEnabled) return;

  const tripsCol = await col('detected_trips');
  const existing = await tripsCol.find({ user_id: uid }).toArray();
  const existingByEntry = new Set();
  for (const t of existing) {
    for (const eid of t.entry_ids || []) existingByEntry.add(String(eid));
  }

  const devIds = await getUserDeviceIds(uid);
  const ownerFilter = buildUserCacheOwnerFilter(uid, devIds);
  const cacheCol = await col('file_metadata_cache');
  const rows = await cacheCol
    .find({
      ...ownerFilter,
      is_dir: false,
      is_thumb_pack: { $ne: true },
      parent_id: { $ne: '__system' },
      is_deleted: { $ne: true },
      is_archived: { $ne: true },
      is_screenshot: { $ne: true },
    })
    .sort({ taken_at: 1 })
    .limit(3000)
    .toArray();

  const media = deduplicateAssetRows(rows)
    .map(normalizeAssetForTimeline)
    .filter((d) => d.media_kind === 'photo' || d.media_kind === 'video')
    .sort((a, b) => new Date(a.taken_at).getTime() - new Date(b.taken_at).getTime());

  if (media.length < 6) return;

  const GAP_MS = 24 * 3600 * 1000;
  const MAX_TRIP_MS = 21 * 86_400_000;
  const clusters = [];
  let current = [media[0]];

  for (let i = 1; i < media.length; i++) {
    const prevMs = new Date(media[i - 1].taken_at).getTime();
    const curMs = new Date(media[i].taken_at).getTime();
    const startMs = new Date(current[0].taken_at).getTime();
    if (curMs - prevMs <= GAP_MS && curMs - startMs <= MAX_TRIP_MS) {
      current.push(media[i]);
    } else {
      clusters.push(current);
      current = [media[i]];
    }
  }
  if (current.length > 0) clusters.push(current);

  const now = new Date();
  for (const cl of clusters) {
    const start = new Date(cl[0].taken_at);
    const end = new Date(cl[cl.length - 1].taken_at);
    const spanHours = (end.getTime() - start.getTime()) / 3600_000;
    const distinctDays = new Set(cl.map((x) => x.capture_day)).size;

    // Anti-noise filter: avoid flagging ordinary daily photos unless multi-day or high-volume outing
    if (cl.length < 6) continue;
    if (distinctDays < 2 && (cl.length < 10 || spanHours < 3)) continue;

    const entryIds = cl.map((x) => String(x.entry_id)).filter(Boolean);
    const overlapCount = entryIds.filter((eid) => existingByEntry.has(eid)).length;
    if (overlapCount >= Math.ceil(entryIds.length * 0.6)) continue;

    const photoCount = cl.filter((x) => x.media_kind === 'photo').length;
    const videoCount = cl.filter((x) => x.media_kind === 'video').length;
    const confidence = Math.min(0.85, Math.round((0.45 + Math.min(0.4, distinctDays * 0.08 + cl.length * 0.005)) * 100) / 100);
    const tripId = `trip_t_${crypto
      .createHash('sha1')
      .update(`${uid}:${start.toISOString().slice(0, 10)}:${end.toISOString().slice(0, 10)}`)
      .digest('hex')
      .slice(0, 16)}`;

    await tripsCol.updateOne(
      { id: tripId, user_id: uid },
      {
        $setOnInsert: {
          id: tripId,
          user_id: uid,
          created_at: now,
          status: 'suggested',
          encrypted_trip_meta: null,
        },
        $set: {
          start_date: start,
          end_date: end,
          photo_count: photoCount,
          video_count: videoCount,
          cover_entry_id: entryIds[0] || null,
          entry_ids: entryIds,
          confidence,
          has_location: false,
          source: 'temporal',
          updated_at: now,
        },
      },
      { upsert: true }
    );
  }
}

export async function listTripsForUser(userId, { includeDismissed = false, detectTemporal = true } = {}) {
  const uid = String(userId);
  const prefs = await getIntelligencePrefs(uid);
  if (!prefs.enabled || !prefs.tripsEnabled) return [];

  if (detectTemporal) {
    await ensureTemporalTripsDetected(uid).catch(() => {});
  }

  const tripsCol = await col('detected_trips');
  const filter = {
    user_id: uid,
    ...(includeDismissed ? {} : { status: { $ne: 'dismissed' } }),
  };
  const docs = await tripsCol.find(filter).sort({ start_date: -1 }).limit(120).toArray();
  return docs.map(formatTripDto);
}

/**
 * Persists client-detected trips (with GPS Haversine clustering & E2EE encrypted_trip_meta).
 * Preserves any trip IDs the user already manually confirmed/dismissed/renamed.
 */
export async function syncClientDetectedTrips(userId, trips = []) {
  const uid = String(userId);
  const prefs = await getIntelligencePrefs(uid);
  if (!prefs.enabled || !prefs.tripsEnabled) return { synced: 0, trips: [] };
  if (!Array.isArray(trips) || trips.length === 0) {
    return { synced: 0, trips: await listTripsForUser(uid, { detectTemporal: false }) };
  }

  const tripsCol = await col('detected_trips');
  const now = new Date();
  let synced = 0;

  for (const t of trips.slice(0, 100)) {
    const tid = String(t?.id || '').trim();
    const entryIds = Array.isArray(t?.entryIds) ? Array.from(new Set(t.entryIds.map(String))).filter(Boolean) : [];
    if (!tid || entryIds.length < 3) continue;

    const existing = await tripsCol.findOne({ id: tid, user_id: uid });
    if (existing && (existing.status === 'dismissed' || existing.status === 'confirmed')) {
      continue; // Never overwrite explicit user confirmation/dismissal/rename
    }

    const start = t.startDate ? new Date(t.startDate) : now;
    const end = t.endDate ? new Date(t.endDate) : start;

    await tripsCol.updateOne(
      { id: tid, user_id: uid },
      {
        $setOnInsert: { id: tid, user_id: uid, created_at: now, status: 'suggested' },
        $set: {
          start_date: Number.isNaN(start.getTime()) ? now : start,
          end_date: Number.isNaN(end.getTime()) ? start : end,
          photo_count: Math.max(0, Math.trunc(Number(t.photoCount || 0))),
          video_count: Math.max(0, Math.trunc(Number(t.videoCount || 0))),
          cover_entry_id: String(t.coverEntryId || entryIds[0] || ''),
          entry_ids: entryIds,
          confidence: Math.max(0.1, Math.min(1, Number(t.confidence || 0.75))),
          has_location: Boolean(t.hasLocation),
          source: t.hasLocation ? 'client_gps' : 'temporal',
          ...(t.encryptedTripMeta ? { encrypted_trip_meta: String(t.encryptedTripMeta) } : {}),
          updated_at: now,
        },
      },
      { upsert: true }
    );
    synced++;
  }

  return { synced, trips: await listTripsForUser(uid, { detectTemporal: false }) };
}

export async function getTripWithItems(userId, tripId) {
  const uid = String(userId);
  const tripsCol = await col('detected_trips');
  const trip = await tripsCol.findOne({ id: String(tripId), user_id: uid });
  if (!trip) return null;

  const entryIds = Array.isArray(trip.entry_ids) ? trip.entry_ids : [];
  const devsCol = await col('devices');
  const devs = await devsCol.find({ user_id: uid }).toArray();
  const deviceOnlineMap = new Map(devs.map((d) => [d.id, isDeviceConnected(d.id) || d.status === 'online']));
  const ownerFilter = buildUserCacheOwnerFilter(
    uid,
    devs.map((d) => String(d.id))
  );

  const cacheCol = await col('file_metadata_cache');
  const rows =
    entryIds.length > 0
      ? await cacheCol
          .find({ ...ownerFilter, entry_id: { $in: entryIds }, is_deleted: { $ne: true } })
          .sort({ taken_at: 1 })
          .toArray()
      : [];

  const items = deduplicateAssetRows(rows)
    .map(normalizeAssetForTimeline)
    .map((doc) => ({
      ...mapCacheRowToDto(doc, Boolean(deviceOnlineMap.get(doc.device_id))),
      takenAt: new Date(doc.taken_at).toISOString(),
      mediaKind: doc.media_kind,
      isFavorite: Boolean(doc.is_favorite),
    }));

  return { trip: formatTripDto(trip), items };
}

export async function updateTrip(userId, tripId, { status, encryptedTripMeta, coverEntryId, entryIds } = {}) {
  const uid = String(userId);
  const tripsCol = await col('detected_trips');
  const existing = await tripsCol.findOne({ id: String(tripId), user_id: uid });
  if (!existing) return null;

  const setFields = { updated_at: new Date() };
  if (status && ['suggested', 'confirmed', 'dismissed'].includes(String(status))) {
    setFields.status = String(status);
  }
  if (encryptedTripMeta !== undefined) {
    setFields.encrypted_trip_meta = encryptedTripMeta ? String(encryptedTripMeta) : null;
  }
  if (coverEntryId !== undefined) {
    setFields.cover_entry_id = coverEntryId ? String(coverEntryId) : null;
  }
  if (Array.isArray(entryIds)) {
    setFields.entry_ids = Array.from(new Set(entryIds.map(String))).filter(Boolean);
  }

  await tripsCol.updateOne({ id: existing.id, user_id: uid }, { $set: setFields });
  return formatTripDto(await tripsCol.findOne({ id: existing.id, user_id: uid }));
}

export async function mergeTripsForUser(userId, tripIds = [], encryptedTripMeta = null) {
  const uid = String(userId);
  const cleanIds = Array.from(new Set(tripIds.map(String))).filter(Boolean);
  if (cleanIds.length < 2) throw Object.assign(new Error('At least 2 trips are required to merge'), { status: 400 });

  const tripsCol = await col('detected_trips');
  const docs = await tripsCol.find({ user_id: uid, id: { $in: cleanIds } }).toArray();
  if (docs.length < 2) throw Object.assign(new Error('Matching trips not found'), { status: 404 });

  const allEntries = Array.from(new Set(docs.flatMap((d) => d.entry_ids || [])));
  const minStart = new Date(Math.min(...docs.map((d) => new Date(d.start_date || Date.now()).getTime())));
  const maxEnd = new Date(Math.max(...docs.map((d) => new Date(d.end_date || Date.now()).getTime())));
  const primary = docs[0];
  const now = new Date();

  await tripsCol.updateOne(
    { id: primary.id, user_id: uid },
    {
      $set: {
        start_date: minStart,
        end_date: maxEnd,
        entry_ids: allEntries,
        photo_count: docs.reduce((s, d) => s + Number(d.photo_count || 0), 0),
        video_count: docs.reduce((s, d) => s + Number(d.video_count || 0), 0),
        cover_entry_id: primary.cover_entry_id || allEntries[0] || null,
        status: 'confirmed',
        confidence: Math.max(...docs.map((d) => Number(d.confidence || 0.7))),
        has_location: docs.some((d) => Boolean(d.has_location)),
        source: 'manual',
        ...(encryptedTripMeta ? { encrypted_trip_meta: String(encryptedTripMeta) } : {}),
        updated_at: now,
      },
    }
  );
  const removeIds = docs.slice(1).map((d) => d.id);
  if (removeIds.length > 0) {
    await tripsCol.deleteMany({ user_id: uid, id: { $in: removeIds } });
  }
  return formatTripDto(await tripsCol.findOne({ id: primary.id, user_id: uid }));
}

export async function splitTripForUser(userId, tripId, { splitAtEntryId = '', moveEntryIds = [], encryptedTripMetaNew = null } = {}) {
  const uid = String(userId);
  const tripsCol = await col('detected_trips');
  const existing = await tripsCol.findOne({ id: String(tripId), user_id: uid });
  if (!existing) throw Object.assign(new Error('Trip not found'), { status: 404 });

  const origIds = Array.isArray(existing.entry_ids) ? existing.entry_ids : [];
  let rightIds = Array.isArray(moveEntryIds) && moveEntryIds.length > 0 ? moveEntryIds.map(String) : [];
  if (rightIds.length === 0 && splitAtEntryId) {
    const idx = origIds.indexOf(String(splitAtEntryId));
    if (idx > 0) rightIds = origIds.slice(idx);
  }
  const rightSet = new Set(rightIds);
  const leftIds = origIds.filter((id) => !rightSet.has(id));
  if (leftIds.length === 0 || rightIds.length === 0) {
    throw Object.assign(new Error('Split must leave items in both trips'), { status: 400 });
  }

  const now = new Date();
  const newId = `trip_s_${crypto.randomUUID().slice(0, 12)}`;
  await tripsCol.updateOne(
    { id: existing.id, user_id: uid },
    {
      $set: {
        entry_ids: leftIds,
        photo_count: leftIds.length,
        video_count: 0,
        cover_entry_id: leftIds[0] || null,
        status: 'confirmed',
        updated_at: now,
      },
    }
  );
  const newDoc = {
    id: newId,
    user_id: uid,
    start_date: existing.start_date,
    end_date: existing.end_date,
    photo_count: rightIds.length,
    video_count: 0,
    cover_entry_id: rightIds[0] || null,
    entry_ids: rightIds,
    confidence: 0.9,
    has_location: Boolean(existing.has_location),
    status: 'confirmed',
    source: 'manual',
    encrypted_trip_meta: encryptedTripMetaNew ? String(encryptedTripMetaNew) : null,
    created_at: now,
    updated_at: now,
  };
  await tripsCol.insertOne(newDoc);
  return {
    updatedTrip: formatTripDto(await tripsCol.findOne({ id: existing.id, user_id: uid })),
    createdTrip: formatTripDto(newDoc),
  };
}
