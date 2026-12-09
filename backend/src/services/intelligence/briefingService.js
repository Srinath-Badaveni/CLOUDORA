import { col } from '../../db/mongo.js';
import { buildMemoriesForUser } from '../photosService.js';
import { getIntelligencePrefs } from './prefsService.js';
import { evaluateStorageGuardian } from './storageGuardianService.js';
import { listTripsForUser } from './tripsService.js';
import { listUserNotifications } from './notificationService.js';

export function resolveLocalDateInfo(timeZone = 'UTC', date = new Date()) {
  try {
    const fmt = new Intl.DateTimeFormat('en-CA', {
      timeZone,
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      hour12: false,
    });
    const parts = fmt.formatToParts(date);
    const get = (type) => parts.find((p) => p.type === type)?.value || '00';
    return {
      dateKey: `${get('year')}-${get('month')}-${get('day')}`,
      monthDay: `${get('month')}-${get('day')}`,
      hour: Number(get('hour')) % 24,
      minute: Number(get('minute')),
    };
  } catch {
    const iso = date.toISOString();
    return {
      dateKey: iso.slice(0, 10),
      monthDay: iso.slice(5, 10),
      hour: date.getUTCHours(),
      minute: date.getUTCMinutes(),
    };
  }
}

/**
 * Generates or returns the cached daily briefing for today's local date.
 * Strictly grounded in actual database records — never invents counts or status.
 */
export async function getOrGenerateDailyBriefing(userId, { forceRefresh = false } = {}) {
  const uid = String(userId);
  const prefs = await getIntelligencePrefs(uid);
  if (!prefs.enabled || !prefs.briefingEnabled) {
    return {
      enabled: false,
      disabledReason: !prefs.enabled ? 'Intelligence is disabled' : 'Daily briefing is disabled',
      dateKey: resolveLocalDateInfo(prefs.timezone).dateKey,
      bullets: [],
      stats: null,
    };
  }

  const { dateKey, monthDay, hour } = resolveLocalDateInfo(prefs.timezone);
  const briefCol = await col('daily_briefings');
  if (!forceRefresh) {
    const cached = await briefCol.findOne({ user_id: uid, date_key: dateKey });
    if (cached?.payload) {
      return cached.payload;
    }
  }

  const since24h = new Date(Date.now() - 24 * 3600 * 1000);
  const [cacheCol, guardian, memories, trips, notifications] = await Promise.all([
    col('file_metadata_cache'),
    evaluateStorageGuardian(uid),
    prefs.memoriesEnabled ? buildMemoriesForUser(uid, { monthDayOverride: monthDay }) : Promise.resolve(null),
    prefs.tripsEnabled ? listTripsForUser(uid, { detectTemporal: true }) : Promise.resolve([]),
    listUserNotifications(uid, { limit: 15 }),
  ]);

  const recentDocs = await cacheCol
    .find({
      user_id: uid,
      is_dir: false,
      is_thumb_pack: { $ne: true },
      is_deleted: { $ne: true },
      uploaded_at: { $gte: since24h },
    })
    .project({ media_kind: 1, drive_file_id: 1, cloud_cache_key: 1, filebase_object_key: 1, video_cache_file_id: 1 })
    .toArray();

  let photosAdded24h = 0;
  let videosAdded24h = 0;
  let backedUp24h = 0;
  for (const d of recentDocs) {
    if (d.media_kind === 'video') videosAdded24h++;
    else if (d.media_kind === 'photo') photosAdded24h++;
    if (d.drive_file_id || d.cloud_cache_key || d.filebase_object_key || d.video_cache_file_id) {
      backedUp24h++;
    }
  }

  const onThisDayCount = (memories?.onThisDay || []).length;
  const newMemoriesCount = onThisDayCount + ((memories?.monthly || []).length > 0 ? 1 : 0);
  const recentTripsCount = trips.filter((t) => t.status === 'suggested').length;
  const unresolvedIssues = notifications.filter((n) => n.priority !== 'INFORMATIONAL' && !n.readAt).length;

  const bullets = [];
  if (photosAdded24h > 0 || videosAdded24h > 0) {
    bullets.push(`${photosAdded24h} photo(s) and ${videosAdded24h} video(s) added in the last 24 hours (${backedUp24h} backed up to cloud).`);
  } else {
    bullets.push(`No new photos or videos uploaded in the last 24 hours.`);
  }

  if (guardian.overallStatus === 'healthy') {
    bullets.push(`All ${guardian.providers.filter((p) => p.enabled).length} enabled cloud destination(s) are healthy.`);
  } else {
    const firstIssue = guardian.findings[0];
    bullets.push(firstIssue ? `${firstIssue.title}: ${firstIssue.message}` : `Storage Guardian detected ${guardian.findings.length} item(s) needing attention.`);
  }

  if (guardian.backlog.pendingJobs > 0 || guardian.backlog.failedJobs > 0) {
    bullets.push(`${guardian.backlog.pendingJobs} pending and ${guardian.backlog.failedJobs} failed transfer(s) in queue.`);
  }
  if (onThisDayCount > 0) {
    bullets.push(`${onThisDayCount} "On This Day" memory collection(s) ready from earlier years.`);
  }
  if (recentTripsCount > 0) {
    bullets.push(`${recentTripsCount} detected trip grouping(s) awaiting your review.`);
  }

  const suggestion =
    guardian.findings.length > 0
      ? { label: guardian.findings[0].title, actionRoute: guardian.findings[0].actionRoute }
      : trips.length > 0
      ? { label: 'Review your latest detected trip memories', actionRoute: 'intelligence' }
      : onThisDayCount > 0
      ? { label: 'Revisit today’s On This Day memories', actionRoute: 'memories' }
      : { label: 'Try natural-language search (e.g. "largest videos")', actionRoute: 'search' };

  const greeting = hour < 12 ? 'Good morning' : hour < 17 ? 'Good afternoon' : 'Good evening';
  const payload = {
    enabled: true,
    id: `${uid}:${dateKey}`,
    dateKey,
    timezone: prefs.timezone,
    headline: `${greeting}! Your Cloudora briefing is ready.`,
    bullets,
    suggestion,
    stats: {
      photosAdded24h,
      videosAdded24h,
      backedUp24h,
      pendingBackups: guardian.backlog.pendingJobs,
      failedTransfers: guardian.backlog.failedJobs,
      newMemoriesCount,
      recentTripsCount,
      unresolvedIssues,
      guardianStatus: guardian.overallStatus,
    },
    generatedAt: new Date().toISOString(),
  };

  await briefCol.updateOne(
    { user_id: uid, date_key: dateKey },
    { $set: { id: payload.id, user_id: uid, date_key: dateKey, payload, generated_at: new Date() } },
    { upsert: true }
  );

  return payload;
}
