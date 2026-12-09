import crypto from 'crypto';
import { col } from '../../db/mongo.js';
import { getIntelligencePrefs } from './prefsService.js';

export const ACTIVITY_CATEGORIES = new Set([
  'upload',
  'download',
  'backup',
  'restore',
  'delete',
  'album',
  'search',
  'memory',
  'trip',
  'storage',
  'device',
  'notification',
]);

/**
 * Non-blocking zero-knowledge activity event recorder.
 * Never logs plaintext filenames/paths or throws errors into core Cloudora operations.
 */
export async function recordActivityEvent({
  userId,
  category = 'upload',
  action = 'event',
  status = 'ok', // 'ok' | 'failed' | 'warning' | 'info'
  deviceId = '',
  mediaKind = '',
  backupStatus = '',
  provider = '',
  count = 1,
  itemCount = undefined,
  sizeBytes = 0,
  targetId = '',
  detail = '',
}) {
  if (!userId) return null;
  try {
    const uid = String(userId);
    const prefs = await getIntelligencePrefs(uid);
    if (!prefs.enabled) return null;

    const retentionDays = Math.max(7, Math.min(365, Number(prefs.activityRetentionDays || 90)));
    const now = new Date();
    const expiresAt = new Date(now.getTime() + retentionDays * 86_400_000);
    const safeCategory = ACTIVITY_CATEGORIES.has(String(category)) ? String(category) : 'upload';

    const doc = {
      id: crypto.randomUUID(),
      user_id: uid,
      category: safeCategory,
      action: String(action || 'event').slice(0, 64),
      status: ['ok', 'failed', 'warning', 'info'].includes(String(status)) ? String(status) : 'ok',
      device_id: String(deviceId || ''),
      media_kind: String(mediaKind || ''),
      backup_status: String(backupStatus || ''),
      provider: String(provider || ''),
      count: Math.max(1, Math.trunc(Number(itemCount ?? count) || 1)),
      size_bytes: Math.max(0, Number(sizeBytes) || 0),
      target_id: String(targetId || '').slice(0, 128),
      detail: String(detail || '').slice(0, 260),
      created_at: now,
      expires_at: expiresAt,
    };

    const actCol = await col('activity_events');
    await actCol.insertOne(doc);

    // Opportunistic expired record cleanup (~10% of writes)
    if (Math.random() < 0.1) {
      await actCol.deleteMany({ user_id: uid, expires_at: { $lt: now } }).catch(() => {});
    }
    return doc;
  } catch {
    return null;
  }
}

export async function queryActivityTimeline(
  userId,
  {
    category = '',
    deviceId = '',
    mediaKind = '',
    backupStatus = '',
    status = '',
    fromDate = '',
    toDate = '',
    limit = 60,
    offset = 0,
  } = {}
) {
  const uid = String(userId);
  const prefs = await getIntelligencePrefs(uid);
  if (!prefs.enabled) {
    return { disabled: true, items: [], total: 0, summary: { byCategory: {}, failures24h: 0, uploads24h: 0 } };
  }

  const now = new Date();
  const actCol = await col('activity_events');
  const filter = {
    user_id: uid,
    expires_at: { $gt: now },
    ...(category ? { category: String(category) } : {}),
    ...(deviceId ? { device_id: String(deviceId) } : {}),
    ...(mediaKind ? { media_kind: String(mediaKind) } : {}),
    ...(backupStatus ? { backup_status: String(backupStatus) } : {}),
    ...(status ? { status: String(status) } : {}),
  };

  if (fromDate || toDate) {
    const range = {};
    if (fromDate) {
      const d = new Date(String(fromDate));
      if (!Number.isNaN(d.getTime())) range.$gte = d;
    }
    if (toDate) {
      const d = new Date(String(toDate));
      if (!Number.isNaN(d.getTime())) range.$lte = d;
    }
    if (Object.keys(range).length > 0) filter.created_at = range;
  }

  const safeLimit = Math.min(200, Math.max(1, Number(limit) || 60));
  const safeOffset = Math.max(0, Number(offset) || 0);

  const [rows, total] = await Promise.all([
    actCol.find(filter).sort({ created_at: -1 }).skip(safeOffset).limit(safeLimit).toArray(),
    actCol.countDocuments(filter),
  ]);

  // Fast 7-day breakdown summary from recent events
  const weekAgo = new Date(Date.now() - 7 * 86_400_000);
  const dayAgo = Date.now() - 86_400_000;
  const recentRows = await actCol
    .find({ user_id: uid, created_at: { $gte: weekAgo } })
    .sort({ created_at: -1 })
    .limit(500)
    .toArray();

  const byCategory = {};
  let failures24h = 0;
  let uploads24h = 0;
  for (const r of recentRows) {
    byCategory[r.category] = (byCategory[r.category] || 0) + Number(r.count || 1);
    const ms = new Date(r.created_at).getTime();
    if (ms >= dayAgo) {
      if (r.status === 'failed') failures24h += 1;
      if (r.category === 'upload' || r.category === 'backup') uploads24h += Number(r.count || 1);
    }
  }

  return {
    disabled: false,
    items: rows.map((r) => ({
      id: r.id,
      category: r.category,
      action: r.action,
      status: r.status,
      deviceId: r.device_id || null,
      mediaKind: r.media_kind || null,
      backupStatus: r.backup_status || null,
      provider: r.provider || null,
      count: Number(r.count || 1),
      sizeBytes: Number(r.size_bytes || 0),
      targetId: r.target_id || null,
      detail: r.detail || '',
      createdAt: r.created_at ? new Date(r.created_at).toISOString() : null,
    })),
    total,
    summary: {
      byCategory,
      failures24h,
      uploads24h,
    },
  };
}
