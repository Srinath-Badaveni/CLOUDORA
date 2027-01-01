import crypto from 'node:crypto';
import { col } from '../../db/mongo.js';
import { getCapsulePreferences } from './capsulePreferencesService.js';
import { appendTimelineEvent } from '../timeline/timelineService.js';
import { emitNotification, PRIORITIES } from '../../services/intelligence/notificationService.js';

export const SCORING_WEIGHTS = {
  eventSignificance: 0.25,
  temporalClustering: 0.20,
  locationClustering: 0.15,
  userImportance: 0.20,
  mediaQuality: 0.10,
  relationshipConfidence: 0.10,
};

export const SCORING_THRESHOLDS = {
  dailyMinScore: 0.58,
  dailyMinItems: 4,
  eventMinScore: 0.52,
  eventMinItems: 3,
  travelMinItems: 5,
  monthlyMinItems: 6,
  yearlyMinItems: 12,
};

function haversineMeters(lat1, lon1, lat2, lon2) {
  const R = 6371000;
  const toRad = (d) => (d * Math.PI) / 180;
  const dLat = toRad(lat2 - lat1);
  const dLon = toRad(lon2 - lon1);
  const a =
    Math.sin(dLat / 2) ** 2 +
    Math.cos(toRad(lat1)) * Math.cos(toRad(lat2)) * Math.sin(dLon / 2) ** 2;
  return 2 * R * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
}

export function scoreMemoryCluster(items = [], weights = SCORING_WEIGHTS) {
  if (!Array.isArray(items) || items.length === 0) return 0;
  const count = items.length;
  const favRatio = items.filter((i) => i.is_favorite).length / count;
  const videoRatio = items.filter((i) => i.media_kind === 'video').length / count;
  const nonScreenshotRatio = items.filter((i) => !i.is_screenshot).length / count;
  const geoItems = items.filter((i) => i.gps_lat != null && i.gps_lon != null);
  const hasGeo = geoItems.length > 0 ? 1 : 0;

  const temporalScore = Math.min(1, count / 10);
  const locationScore = hasGeo ? Math.min(1, geoItems.length / Math.max(1, count) + 0.3) : 0.25;
  const userImportance = Math.min(1, favRatio * 1.5 + (items.some((i) => i.pinned_important) ? 0.4 : 0));
  const mediaQuality = Math.min(1, nonScreenshotRatio * 0.8 + videoRatio * 0.2);
  const eventSignificance = Math.min(1, (count >= 5 ? 0.7 : 0.4) + favRatio * 0.3);
  const relationshipConfidence = Math.min(1, count >= 3 ? 0.75 : 0.4);

  return Number(
    (
      eventSignificance * weights.eventSignificance +
      temporalScore * weights.temporalClustering +
      locationScore * weights.locationClustering +
      userImportance * weights.userImportance +
      mediaQuality * weights.mediaQuality +
      relationshipConfidence * weights.relationshipConfidence
    ).toFixed(4)
  );
}

export function clusterMediaByTimeAndLocation(items = [], { temporalGapMs = 4 * 3600 * 1000, radiusMeters = 500 } = {}) {
  const sorted = [...items]
    .filter((i) => !i.is_screenshot && !i.is_deleted)
    .sort((a, b) => new Date(a.taken_at || a.uploaded_at || 0).getTime() - new Date(b.taken_at || b.uploaded_at || 0).getTime());

  const clusters = [];
  let current = [];
  for (const item of sorted) {
    if (current.length === 0) {
      current.push(item);
      continue;
    }
    const prev = current[current.length - 1];
    const tPrev = new Date(prev.taken_at || prev.uploaded_at || 0).getTime();
    const tCurr = new Date(item.taken_at || item.uploaded_at || 0).getTime();
    const withinTime = tCurr - tPrev <= temporalGapMs;

    let withinSpace = true;
    if (prev.gps_lat != null && prev.gps_lon != null && item.gps_lat != null && item.gps_lon != null) {
      withinSpace = haversineMeters(prev.gps_lat, prev.gps_lon, item.gps_lat, item.gps_lon) <= radiusMeters;
    }
    if (withinTime && withinSpace) {
      current.push(item);
    } else {
      clusters.push(current);
      current = [item];
    }
  }
  if (current.length > 0) clusters.push(current);
  return clusters;
}

async function upsertAutomaticCapsule({
  userId,
  capsuleType,
  periodKey,
  title,
  summary,
  mediaIds,
  relevanceScore,
  unlockConditions = [],
  state = 'GENERATED',
}) {
  const capsulesCol = await col('capsules');
  const membersCol = await col('capsule_members');
  const dedupKey = `auto:${capsuleType}:${periodKey}`;
  const uniqueIds = Array.from(new Set(mediaIds.map(String)));
  const existing = await capsulesCol.findOne({ owner_user_id: userId, dedup_key: dedupKey });
  const now = new Date();

  if (existing) {
    // Do not silently mutate SEALED or OPENED capsules; only update unsealed GENERATED/DRAFT
    if (['SEALED', 'ELIGIBLE', 'OPENED'].includes(existing.state)) {
      return { capsule: existing, created: false };
    }
    const mergedIds = Array.from(new Set([...(existing.media_ids || []), ...uniqueIds]));
    await capsulesCol.updateOne(
      { id: existing.id },
      {
        $set: {
          title,
          summary,
          media_ids: mergedIds,
          media_count: mergedIds.length,
          relevance_score: relevanceScore,
          version: Number(existing.version || 1) + 1,
          updated_at: now,
        },
      }
    );
    return { capsule: await capsulesCol.findOne({ id: existing.id }), created: false };
  }

  const capsuleId = `cap_${crypto.randomUUID()}`;
  const doc = {
    id: capsuleId,
    owner_user_id: userId,
    title: String(title).slice(0, 120),
    summary: String(summary || '').slice(0, 500),
    capsule_type: capsuleType,
    period_key: periodKey,
    dedup_key: dedupKey,
    state,
    is_automatic: true,
    relevance_score: relevanceScore,
    media_ids: uniqueIds,
    media_count: uniqueIds.length,
    unlock_conditions: unlockConditions,
    encrypted_payload: '',
    version: 1,
    is_deleted: false,
    created_at: now,
    updated_at: now,
  };
  await capsulesCol.insertOne(doc);
  await membersCol.updateOne(
    { capsule_id: capsuleId, user_id: userId },
    {
      $set: { role: 'owner', status: 'active', updated_at: now },
      $setOnInsert: { id: `cmem_${crypto.randomUUID()}`, capsule_id: capsuleId, user_id: userId, created_at: now },
    },
    { upsert: true }
  );
  await appendTimelineEvent({
    userId,
    entityId: capsuleId,
    entityType: 'capsule',
    moduleName: 'capsule',
    eventType: 'CAPSULE_GENERATED',
    version: 1,
    publicSummary: `Auto-preserved ${capsuleType.toLowerCase()} capsule: ${doc.title}`,
  });
  return { capsule: doc, created: true };
}

export async function runAutomaticCapsuleDiscovery(userId, { maxScan = 2000 } = {}) {
  const prefs = await getCapsulePreferences(userId);
  if (!prefs.autoDiscoveryEnabled) return { skipped: true, createdCount: 0 };

  const jobsCol = await col('capsule_generation_jobs');
  const jobId = `cgen_${crypto.randomUUID()}`;
  const now = new Date();
  await jobsCol.insertOne({
    id: jobId,
    user_id: userId,
    idempotency_key: `sweep:${userId}:${now.toISOString().slice(0, 13)}`,
    status: 'PROCESSING',
    created_at: now,
    updated_at: now,
  }).catch(() => {});

  const cacheCol = await col('file_metadata_cache');
  const rows = await cacheCol
    .find({
      user_id: userId,
      is_dir: false,
      is_deleted: { $ne: true },
      is_thumb_pack: { $ne: true },
    })
    .sort({ taken_at: -1, uploaded_at: -1 })
    .limit(maxScan)
    .toArray();

  let createdCount = 0;
  const clusters = clusterMediaByTimeAndLocation(rows);

  // 1. Event & Daily Capsules
  for (const cl of clusters) {
    const score = scoreMemoryCluster(cl);
    const firstDate = new Date(cl[0].taken_at || cl[0].uploaded_at || Date.now());
    const dayKey = firstDate.toISOString().slice(0, 10);
    const mediaIds = cl.map((i) => i.entry_id || i.id);

    if (prefs.eventEnabled && cl.length >= SCORING_THRESHOLDS.eventMinItems && score >= SCORING_THRESHOLDS.eventMinScore) {
      const r = await upsertAutomaticCapsule({
        userId,
        capsuleType: 'EVENT',
        periodKey: `${dayKey}:${mediaIds[0]}`,
        title: `Moments from ${dayKey}`,
        summary: `Automatically grouped ${mediaIds.length} captured memories.`,
        mediaIds,
        relevanceScore: score,
      });
      if (r.created) createdCount++;
    } else if (prefs.dailyEnabled && cl.length >= SCORING_THRESHOLDS.dailyMinItems && score >= SCORING_THRESHOLDS.dailyMinScore) {
      const r = await upsertAutomaticCapsule({
        userId,
        capsuleType: 'DAILY',
        periodKey: dayKey,
        title: `Daily Highlights · ${dayKey}`,
        summary: `${mediaIds.length} meaningful memories from ${dayKey}.`,
        mediaIds,
        relevanceScore: score,
      });
      if (r.created) createdCount++;
    }
  }

  // 2. Monthly & Yearly Capsules
  const byMonth = new Map();
  const byYear = new Map();
  for (const r of rows) {
    if (r.is_screenshot) continue;
    const d = new Date(r.taken_at || r.uploaded_at || 0);
    if (!Number.isFinite(d.getTime()) || d.getUTCFullYear() < 1990) continue;
    const ym = d.toISOString().slice(0, 7);
    const y = String(d.getUTCFullYear());
    if (!byMonth.has(ym)) byMonth.set(ym, []);
    byMonth.get(ym).push(r);
    if (!byYear.has(y)) byYear.set(y, []);
    byYear.get(y).push(r);
  }

  if (prefs.monthlyEnabled) {
    for (const [ym, items] of byMonth.entries()) {
      if (items.length < SCORING_THRESHOLDS.monthlyMinItems) continue;
      const score = scoreMemoryCluster(items);
      const r = await upsertAutomaticCapsule({
        userId,
        capsuleType: 'MONTHLY',
        periodKey: ym,
        title: `Monthly Recap · ${ym}`,
        summary: `${items.length} preserved memories from ${ym}.`,
        mediaIds: items.map((i) => i.entry_id || i.id),
        relevanceScore: score,
      });
      if (r.created) createdCount++;
    }
  }

  if (prefs.yearlyEnabled) {
    for (const [y, items] of byYear.entries()) {
      if (items.length < SCORING_THRESHOLDS.yearlyMinItems) continue;
      const score = scoreMemoryCluster(items);
      const futureYears = Math.max(1, Number(prefs.futureDefaultYears || 3));
      const unlockAtMs = new Date(Date.UTC(Number(y) + futureYears, 0, 1, 0, 0, 0)).getTime();
      const r = await upsertAutomaticCapsule({
        userId,
        capsuleType: 'YEARLY',
        periodKey: y,
        title: `Year in Review · ${y}`,
        summary: `${items.length} memories archived from ${y}.`,
        mediaIds: items.map((i) => i.entry_id || i.id),
        relevanceScore: score,
        unlockConditions: [{ conditionType: 'DATE', releasePolicy: 'EXACT_DATE', unlockAtMs }],
      });
      if (r.created) createdCount++;
    }
  }

  // 3. Travel Capsules from detected_trips
  if (prefs.travelEnabled) {
    const tripsCol = await col('detected_trips');
    const trips = await tripsCol.find({ user_id: userId }).limit(50).toArray();
    for (const t of trips) {
      const mIds = Array.isArray(t.media_ids) ? t.media_ids : [];
      if (mIds.length < SCORING_THRESHOLDS.travelMinItems) continue;
      const r = await upsertAutomaticCapsule({
        userId,
        capsuleType: 'TRAVEL',
        periodKey: t.id,
        title: t.title || `Trip · ${t.start_date || ''}`,
        summary: `${mIds.length} travel memories.`,
        mediaIds: mIds,
        relevanceScore: 0.82,
      });
      if (r.created) createdCount++;
    }
  }

  await jobsCol.updateOne(
    { id: jobId },
    { $set: { status: 'SYNCED', created_count: createdCount, updated_at: new Date() } }
  );

  if (createdCount > 0 && prefs.notificationsEnabled) {
    await emitNotification({
      userId,
      priority: PRIORITIES.INFORMATIONAL,
      category: 'capsule_discovered',
      dedupKey: `capsule_gen:${new Date().toISOString().slice(0, 10)}`,
      title: `Cloudora preserved ${createdCount} new Time Capsule${createdCount > 1 ? 's' : ''}`,
      message: 'Your memories were automatically grouped and encrypted.',
      actionRoute: 'capsules',
      actionLabel: 'View Capsules',
      cooldownMinutes: 720,
    });
  }

  return { ok: true, scanned: rows.length, createdCount };
}

export async function correctCapsule(userId, capsuleId, { title, summary, addMediaIds = [], removeMediaIds = [] } = {}) {
  const capsulesCol = await col('capsules');
  const cap = await capsulesCol.findOne({ id: capsuleId, owner_user_id: userId });
  if (!cap) throw Object.assign(new Error('Capsule not found'), { status: 404 });

  const removeSet = new Set(removeMediaIds.map(String));
  const nextIds = Array.from(
    new Set([...(cap.media_ids || []).filter((id) => !removeSet.has(String(id))), ...addMediaIds.map(String)])
  );
  const nextVer = Number(cap.version || 1) + 1;
  await capsulesCol.updateOne(
    { id: capsuleId },
    {
      $set: {
        ...(title ? { title: String(title).slice(0, 120) } : {}),
        ...(summary != null ? { summary: String(summary).slice(0, 500) } : {}),
        media_ids: nextIds,
        media_count: nextIds.length,
        version: nextVer,
        updated_at: new Date(),
      },
    }
  );
  return capsulesCol.findOne({ id: capsuleId });
}

export async function mergeCapsules(userId, sourceCapsuleId, targetCapsuleId) {
  const capsulesCol = await col('capsules');
  const src = await capsulesCol.findOne({ id: sourceCapsuleId, owner_user_id: userId });
  const dst = await capsulesCol.findOne({ id: targetCapsuleId, owner_user_id: userId });
  if (!src || !dst) throw Object.assign(new Error('Capsule not found'), { status: 404 });
  const merged = Array.from(new Set([...(dst.media_ids || []), ...(src.media_ids || [])]));
  await capsulesCol.updateOne(
    { id: dst.id },
    { $set: { media_ids: merged, media_count: merged.length, version: Number(dst.version || 1) + 1, updated_at: new Date() } }
  );
  await capsulesCol.updateOne(
    { id: src.id },
    { $set: { is_deleted: true, state: 'REVOKED', updated_at: new Date() } }
  );
  return capsulesCol.findOne({ id: dst.id });
}
