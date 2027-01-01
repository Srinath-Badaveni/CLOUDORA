import { col } from '../../db/mongo.js';

export const DEFAULT_CAPSULE_PREFS = {
  setupCompleted: false,
  autoDiscoveryEnabled: true,
  dailyEnabled: true,
  monthlyEnabled: true,
  yearlyEnabled: true,
  eventEnabled: true,
  travelEnabled: true,
  peopleOptInEnabled: false, // Requires explicit opt-in
  futureDefaultYears: 3,
  mediaCategories: ['photo', 'video', 'audio', 'document'],
  privateLocalProcessingOnly: true,
  cloudAiConsent: false, // Explicit consent required before any external AI
  wifiOnly: true,
  batteryNotLow: true,
  storageLimitMb: 2048,
  notificationsEnabled: true,
  timezone: 'UTC',
  birthdayMonthDay: '',
  anniversaryMonthDay: '',
  graduationDateIso: '',
};

export async function getCapsulePreferences(userId) {
  const prefsCol = await col('capsule_user_preferences');
  const row = await prefsCol.findOne({ user_id: String(userId) });
  if (!row) return { user_id: String(userId), ...DEFAULT_CAPSULE_PREFS };
  return { ...DEFAULT_CAPSULE_PREFS, ...row };
}

export async function updateCapsulePreferences(userId, patch = {}) {
  const prefsCol = await col('capsule_user_preferences');
  const allowedKeys = Object.keys(DEFAULT_CAPSULE_PREFS);
  const update = { updated_at: new Date() };
  for (const k of allowedKeys) {
    if (Object.prototype.hasOwnProperty.call(patch, k)) {
      update[k] = patch[k];
    }
  }
  await prefsCol.updateOne(
    { user_id: String(userId) },
    {
      $set: update,
      $setOnInsert: { user_id: String(userId), created_at: new Date() },
    },
    { upsert: true }
  );
  return getCapsulePreferences(userId);
}
