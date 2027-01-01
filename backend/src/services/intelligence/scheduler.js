import { col } from '../../db/mongo.js';
import { getIntelligencePrefs } from './prefsService.js';
import { evaluateStorageGuardian } from './storageGuardianService.js';
import { emitNotification, PRIORITIES } from './notificationService.js';
import { getOrGenerateDailyBriefing, resolveLocalDateInfo } from './briefingService.js';
import { runCapsuleReleaseSweep } from '../../modules/capsule/capsuleReleaseScheduler.js';
import { runAutomaticCapsuleDiscovery } from '../../modules/capsule/capsuleIntelligenceService.js';
import { runDueAutomationsSweep } from '../../modules/automation/automationService.js';

/**
 * Periodic bounded background sweep (runs safely via setInterval in index.js):
 * - Evaluates Storage Guardian health & emits deduplicated CRITICAL/IMPORTANT alerts.
 * - Generates Daily Briefing once the user's configured local briefing hour arrives.
 */
export async function runIntelligenceSweepForUser(userId) {
  const uid = String(userId);
  const prefs = await getIntelligencePrefs(uid);
  if (!prefs.enabled) return { skipped: true };

  // 1. Storage Guardian -> prioritized alerts
  const guardian = await evaluateStorageGuardian(uid);
  for (const f of guardian.findings) {
    await emitNotification({
      userId: uid,
      priority: f.priority || PRIORITIES.IMPORTANT,
      category: f.type,
      dedupKey: f.dedupKey,
      title: f.title,
      message: f.message,
      actionRoute: f.actionRoute || 'cloud',
      actionLabel: f.actionRoute === 'transfers' ? 'View Queue' : 'Open Cloud Services',
      cooldownMinutes: f.priority === 'CRITICAL' ? 180 : 480,
    });
  }

  // 2. Due Daily Briefing check
  if (prefs.briefingEnabled) {
    const localNow = resolveLocalDateInfo(prefs.timezone);
    const configuredMin = prefs.briefingHour * 60 + prefs.briefingMinute;
    const currentMin = localNow.hour * 60 + localNow.minute;
    if (currentMin >= configuredMin) {
      const briefCol = await col('daily_briefings');
      const existing = await briefCol.findOne({ user_id: uid, date_key: localNow.dateKey });
      if (!existing) {
        const briefing = await getOrGenerateDailyBriefing(uid, { forceRefresh: false });
        await emitNotification({
          userId: uid,
          priority: PRIORITIES.INFORMATIONAL,
          category: 'daily_briefing',
          dedupKey: `daily_briefing:${localNow.dateKey}`,
          title: briefing.headline || 'Your Daily Cloudora Briefing is ready',
          message: (briefing.bullets || []).slice(0, 2).join(' '),
          actionRoute: 'intelligence',
          actionLabel: 'View Briefing',
          cooldownMinutes: 1440,
        });
      }
    }
  }

  return { ok: true, findings: guardian.findings.length };
}

export async function runGlobalIntelligenceSweep() {
  try {
    await runCapsuleReleaseSweep().catch(() => {});
    await runDueAutomationsSweep().catch(() => {});
    const usersCol = await col('users');
    const users = await usersCol.find({}).project({ id: 1 }).limit(100).toArray();
    for (const u of users) {
      if (!u?.id) continue;
      await runIntelligenceSweepForUser(u.id).catch(() => {});
      await runAutomaticCapsuleDiscovery(u.id, { maxScan: 500 }).catch(() => {});
    }
  } catch {
    // Non-fatal background sweep
  }
}
