import crypto from 'crypto';
import { col } from '../../db/mongo.js';
import { broadcastToUser } from '../../ws/clientHub.js';
import { getIntelligencePrefs } from './prefsService.js';
import { getUserPreferences, recordPreferenceSignal } from './preferenceService.js';

export const PRIORITIES = Object.freeze({
  CRITICAL: 'CRITICAL',
  IMPORTANT: 'IMPORTANT',
  INFORMATIONAL: 'INFORMATIONAL',
});

function isWithinQuietHours(prefs, date = new Date()) {
  if (!prefs.quietHoursEnabled) return false;
  let hour = date.getUTCHours();
  try {
    const parts = new Intl.DateTimeFormat('en-US', {
      hour: 'numeric',
      hour12: false,
      timeZone: prefs.timezone || 'UTC',
    }).formatToParts(date);
    const h = Number(parts.find((p) => p.type === 'hour')?.value);
    if (Number.isFinite(h)) hour = h % 24;
  } catch {
    // fallback UTC
  }
  const start = prefs.quietHoursStart;
  const end = prefs.quietHoursEnd;
  if (start === end) return false;
  if (start < end) return hour >= start && hour < end;
  return hour >= start || hour < end;
}

/**
 * Emits a deduplicated, prioritized notification with cooldown and quiet-hours enforcement.
 */
export async function emitNotification({
  userId,
  priority = PRIORITIES.IMPORTANT,
  category = 'system',
  dedupKey = '',
  title,
  message,
  actionRoute = 'intelligence',
  actionLabel = 'Inspect',
  cooldownMinutes = 360,
  ttlHours = 168,
}) {
  if (!userId || !title) return null;
  const uid = String(userId);
  const prefs = await getIntelligencePrefs(uid);
  if (!prefs.enabled) return null;
  if (priority === PRIORITIES.IMPORTANT && !prefs.importantAlertsEnabled) return null;

  // Respect quiet hours for non-CRITICAL notifications (store silently for morning briefing/history)
  const quiet = isWithinQuietHours(prefs);

  // Check preference-learned notification mute factor if user repeatedly dismissed informational/category alerts
  let effectiveCooldownMin = cooldownMinutes;
  if (priority === PRIORITIES.INFORMATIONAL) {
    const learned = await getUserPreferences(uid).catch(() => null);
    const muteFactor = learned?.notifMuteFactors?.[category]?.score || 0;
    if (muteFactor < -0.5) effectiveCooldownMin = Math.max(cooldownMinutes, 24 * 60);
  }

  const notifCol = await col('intelligence_notifications');
  const now = new Date();
  if (dedupKey) {
    const existing = await notifCol.findOne({ user_id: uid, dedup_key: String(dedupKey) });
    if (existing) {
      const cd = existing.cooldown_until ? new Date(existing.cooldown_until).getTime() : 0;
      if (cd > now.getTime() && !existing.dismissed_at) {
        return existing;
      }
    }
  }

  const doc = {
    id: crypto.randomUUID(),
    user_id: uid,
    priority,
    category: String(category),
    dedup_key: String(dedupKey || crypto.randomUUID()),
    title: String(title).slice(0, 140),
    message: String(message || '').slice(0, 400),
    action_route: String(actionRoute || 'intelligence'),
    action_label: String(actionLabel || 'Open'),
    cooldown_until: new Date(now.getTime() + effectiveCooldownMin * 60 * 1000),
    expires_at: new Date(now.getTime() + ttlHours * 3600 * 1000),
    quiet_suppressed: Boolean(quiet && priority !== PRIORITIES.CRITICAL),
    read_at: null,
    dismissed_at: null,
    created_at: now,
  };

  if (dedupKey) {
    await notifCol.updateOne(
      { user_id: uid, dedup_key: doc.dedup_key },
      { $set: doc },
      { upsert: true }
    );
  } else {
    await notifCol.insertOne(doc);
  }

  if (!doc.quiet_suppressed) {
    broadcastToUser(uid, {
      type: 'INTELLIGENCE_NOTIFICATION',
      notification: formatNotificationDto(doc),
    });
  }
  return doc;
}

export function formatNotificationDto(d) {
  return {
    id: d.id,
    priority: d.priority,
    category: d.category,
    title: d.title,
    message: d.message,
    actionRoute: d.action_route,
    actionLabel: d.action_label,
    quietSuppressed: Boolean(d.quiet_suppressed),
    readAt: d.read_at ? new Date(d.read_at).toISOString() : null,
    dismissedAt: d.dismissed_at ? new Date(d.dismissed_at).toISOString() : null,
    createdAt: d.created_at ? new Date(d.created_at).toISOString() : null,
  };
}

export async function listUserNotifications(userId, { includeDismissed = false, limit = 50 } = {}) {
  const uid = String(userId);
  const now = new Date();
  const notifCol = await col('intelligence_notifications');
  const filter = {
    user_id: uid,
    expires_at: { $gt: now },
    ...(includeDismissed ? {} : { dismissed_at: null }),
  };
  const rows = await notifCol
    .find(filter)
    .sort({ created_at: -1 })
    .limit(Math.min(100, Math.max(1, Number(limit) || 50)))
    .toArray();
  return rows.map(formatNotificationDto);
}

export async function interactWithNotification(userId, notifId, action = 'read') {
  const uid = String(userId);
  const notifCol = await col('intelligence_notifications');
  const existing = await notifCol.findOne({ id: String(notifId), user_id: uid });
  if (!existing) return null;

  const now = new Date();
  const patch =
    action === 'dismiss'
      ? { dismissed_at: now, read_at: existing.read_at || now }
      : action === 'opened'
      ? { read_at: now }
      : { read_at: now };

  await notifCol.updateOne({ id: existing.id, user_id: uid }, { $set: patch });

  await recordPreferenceSignal(uid, {
    group: 'notif',
    key: existing.category || 'system',
    delta: action === 'dismiss' ? -0.25 : 0.2,
  }).catch(() => {});

  const updated = await notifCol.findOne({ id: existing.id, user_id: uid });
  return formatNotificationDto(updated);
}
