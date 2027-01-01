import { col } from '../../db/mongo.js';
import { emitNotification, PRIORITIES } from '../../services/intelligence/notificationService.js';
import { appendTimelineEvent } from '../timeline/timelineService.js';
import { getCapsulePreferences } from './capsulePreferencesService.js';

/**
 * Computes next due timestamp (UTC ms) for recurring/birthday/anniversary/exact policies.
 */
export function computeNextUnlockMs(condition = {}, prefs = {}, nowMs = Date.now()) {
  const policy = String(condition.releasePolicy || condition.conditionType || 'EXACT_DATE').toUpperCase();
  if (policy === 'EXACT_DATE' || policy === 'DATE') {
    return Number(condition.unlockAtMs || 0);
  }
  if (policy === 'RECURRING_YEARLY' || policy === 'BIRTHDAY' || policy === 'ANNIVERSARY') {
    const md =
      policy === 'BIRTHDAY'
        ? prefs.birthdayMonthDay
        : policy === 'ANNIVERSARY'
        ? prefs.anniversaryMonthDay
        : condition.monthDay || '';
    const match = /^(\d{2})-(\d{2})$/.exec(String(md || ''));
    if (!match) return Number(condition.unlockAtMs || 0);
    const month = Number(match[1]) - 1;
    const day = Number(match[2]);
    const now = new Date(nowMs);
    let candidate = Date.UTC(now.getUTCFullYear(), month, day, 0, 0, 0);
    if (candidate <= nowMs && Number(condition.lastReleasedYear || 0) >= now.getUTCFullYear()) {
      candidate = Date.UTC(now.getUTCFullYear() + 1, month, day, 0, 0, 0);
    }
    return candidate;
  }
  return Number(condition.unlockAtMs || 0);
}

/**
 * Idempotent due-job sweep invoked by scheduler.js (also recovers overdue jobs after server restarts).
 */
export async function runCapsuleReleaseSweep(nowMs = Date.now()) {
  const jobsCol = await col('capsule_release_jobs');
  const capsulesCol = await col('capsules');
  const dueJobs = await jobsCol
    .find({
      status: { $in: ['scheduled', 'RETRY'] },
      unlock_at_ms: { $gt: 0, $lte: nowMs },
    })
    .limit(100)
    .toArray();

  let released = 0;
  let expired = 0;
  for (const job of dueJobs) {
    try {
      const cap = await capsulesCol.findOne({ id: job.capsule_id, is_deleted: { $ne: true } });
      if (!cap) {
        await jobsCol.updateOne({ id: job.id }, { $set: { status: 'cancelled', updated_at: new Date() } });
        continue;
      }
      if (cap.expires_at_ms && nowMs > Number(cap.expires_at_ms)) {
        await capsulesCol.updateOne({ id: cap.id }, { $set: { state: 'EXPIRED', updated_at: new Date() } });
        await jobsCol.updateOne({ id: job.id }, { $set: { status: 'expired', updated_at: new Date() } });
        expired++;
        continue;
      }
      if (cap.state === 'SEALED') {
        const res = await capsulesCol.updateOne(
          { id: cap.id, state: 'SEALED' },
          { $set: { state: 'ELIGIBLE', eligible_at: new Date(nowMs), updated_at: new Date() } }
        );
        if (res.modifiedCount > 0) {
          released++;
          const prefs = await getCapsulePreferences(cap.owner_user_id);
          if (prefs.notificationsEnabled) {
            await emitNotification({
              userId: cap.owner_user_id,
              priority: PRIORITIES.IMPORTANT,
              category: 'capsule_unlocked',
              dedupKey: `capsule_eligible:${cap.id}`,
              title: `Time Capsule Unlocked: ${cap.title}`,
              message: 'Your preserved memories are now ready to open.',
              actionRoute: 'capsules',
              actionLabel: 'Open Capsule',
              cooldownMinutes: 1440,
            });
          }
          await appendTimelineEvent({
            userId: cap.owner_user_id,
            entityId: cap.id,
            entityType: 'capsule',
            moduleName: 'capsule',
            eventType: 'CAPSULE_ELIGIBLE',
            publicSummary: `Time Capsule ready to open: ${cap.title}`,
          });
        }
      }
      await jobsCol.updateOne(
        { id: job.id },
        { $set: { status: 'eligible', released_at: new Date(nowMs), updated_at: new Date() } }
      );
    } catch {
      await jobsCol.updateOne(
        { id: job.id },
        { $set: { status: 'RETRY', updated_at: new Date() } }
      ).catch(() => {});
    }
  }
  return { released, expired };
}
