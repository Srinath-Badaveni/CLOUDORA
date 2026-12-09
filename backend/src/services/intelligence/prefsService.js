import { col } from '../../db/mongo.js';

export const DEFAULT_INTELLIGENCE_PREFS = Object.freeze({
  enabled: true,
  briefingEnabled: true,
  briefingHour: 8,
  briefingMinute: 0,
  timezone: 'UTC',
  quietHoursEnabled: false,
  quietHoursStart: 22,
  quietHoursEnd: 7,
  importantAlertsEnabled: true,
  storageWarnPct: 80,
  storageCriticalPct: 95,
  memoriesEnabled: true,
  tripsEnabled: true,
  locationGroupingEnabled: false, // Explicit privacy opt-in (or defaults cleanly when EXIF exists)
  localVisualTaggingEnabled: true,
  onDeviceNlpEnabled: true,
  localOnlySearch: false,
  searchHistoryEnabled: true,
  personalizationEnabled: true,
  activityRetentionDays: 90,
});

function clampInt(val, min, max, fallback) {
  const n = Math.trunc(Number(val));
  if (!Number.isFinite(n)) return fallback;
  return Math.max(min, Math.min(max, n));
}

function sanitizeDoc(doc = {}) {
  return {
    enabled: doc.enabled !== undefined ? Boolean(doc.enabled) : DEFAULT_INTELLIGENCE_PREFS.enabled,
    briefingEnabled:
      doc.briefing_enabled !== undefined ? Boolean(doc.briefing_enabled) : DEFAULT_INTELLIGENCE_PREFS.briefingEnabled,
    briefingHour: clampInt(doc.briefing_hour, 0, 23, DEFAULT_INTELLIGENCE_PREFS.briefingHour),
    briefingMinute: clampInt(doc.briefing_minute, 0, 59, DEFAULT_INTELLIGENCE_PREFS.briefingMinute),
    timezone: String(doc.timezone || DEFAULT_INTELLIGENCE_PREFS.timezone).slice(0, 64),
    quietHoursEnabled:
      doc.quiet_hours_enabled !== undefined
        ? Boolean(doc.quiet_hours_enabled)
        : DEFAULT_INTELLIGENCE_PREFS.quietHoursEnabled,
    quietHoursStart: clampInt(doc.quiet_hours_start, 0, 23, DEFAULT_INTELLIGENCE_PREFS.quietHoursStart),
    quietHoursEnd: clampInt(doc.quiet_hours_end, 0, 23, DEFAULT_INTELLIGENCE_PREFS.quietHoursEnd),
    importantAlertsEnabled:
      doc.important_alerts_enabled !== undefined
        ? Boolean(doc.important_alerts_enabled)
        : DEFAULT_INTELLIGENCE_PREFS.importantAlertsEnabled,
    storageWarnPct: clampInt(doc.storage_warn_pct, 50, 94, DEFAULT_INTELLIGENCE_PREFS.storageWarnPct),
    storageCriticalPct: clampInt(doc.storage_critical_pct, 60, 99, DEFAULT_INTELLIGENCE_PREFS.storageCriticalPct),
    memoriesEnabled:
      doc.memories_enabled !== undefined ? Boolean(doc.memories_enabled) : DEFAULT_INTELLIGENCE_PREFS.memoriesEnabled,
    tripsEnabled: doc.trips_enabled !== undefined ? Boolean(doc.trips_enabled) : DEFAULT_INTELLIGENCE_PREFS.tripsEnabled,
    locationGroupingEnabled:
      doc.location_grouping_enabled !== undefined
        ? Boolean(doc.location_grouping_enabled)
        : DEFAULT_INTELLIGENCE_PREFS.locationGroupingEnabled,
    localVisualTaggingEnabled:
      doc.local_visual_tagging_enabled !== undefined
        ? Boolean(doc.local_visual_tagging_enabled)
        : DEFAULT_INTELLIGENCE_PREFS.localVisualTaggingEnabled,
    onDeviceNlpEnabled:
      doc.on_device_nlp_enabled !== undefined
        ? Boolean(doc.on_device_nlp_enabled)
        : DEFAULT_INTELLIGENCE_PREFS.onDeviceNlpEnabled,
    localOnlySearch:
      doc.local_only_search !== undefined
        ? Boolean(doc.local_only_search)
        : DEFAULT_INTELLIGENCE_PREFS.localOnlySearch,
    searchHistoryEnabled:
      doc.search_history_enabled !== undefined
        ? Boolean(doc.search_history_enabled)
        : DEFAULT_INTELLIGENCE_PREFS.searchHistoryEnabled,
    personalizationEnabled:
      doc.personalization_enabled !== undefined
        ? Boolean(doc.personalization_enabled)
        : DEFAULT_INTELLIGENCE_PREFS.personalizationEnabled,
    activityRetentionDays: clampInt(
      doc.activity_retention_days,
      7,
      365,
      DEFAULT_INTELLIGENCE_PREFS.activityRetentionDays
    ),
    updatedAt: doc.updated_at ? new Date(doc.updated_at).toISOString() : null,
  };
}

/**
 * Loads normalized intelligence settings for a user without mutating existing records.
 */
export async function getIntelligencePrefs(userId) {
  if (!userId) return { ...DEFAULT_INTELLIGENCE_PREFS, updatedAt: null };
  const c = await col('intelligence_prefs');
  const doc = await c.findOne({ user_id: String(userId) });
  return sanitizeDoc(doc || {});
}

/**
 * Updates user-controlled intelligence, notification, briefing, and privacy preferences.
 */
export async function updateIntelligencePrefs(userId, patch = {}) {
  const uid = String(userId);
  const c = await col('intelligence_prefs');
  const current = (await c.findOne({ user_id: uid })) || { user_id: uid };

  const warnPct = clampInt(
    patch.storageWarnPct ?? current.storage_warn_pct,
    50,
    94,
    DEFAULT_INTELLIGENCE_PREFS.storageWarnPct
  );
  const critRaw = clampInt(
    patch.storageCriticalPct ?? current.storage_critical_pct,
    60,
    99,
    DEFAULT_INTELLIGENCE_PREFS.storageCriticalPct
  );
  const critPct = Math.max(warnPct + 1, critRaw);

  const nextSet = {
    user_id: uid,
    enabled: patch.enabled !== undefined ? Boolean(patch.enabled) : current.enabled ?? true,
    briefing_enabled:
      patch.briefingEnabled !== undefined ? Boolean(patch.briefingEnabled) : current.briefing_enabled ?? true,
    briefing_hour: clampInt(patch.briefingHour ?? current.briefing_hour, 0, 23, 8),
    briefing_minute: clampInt(patch.briefingMinute ?? current.briefing_minute, 0, 59, 0),
    timezone: String(patch.timezone ?? current.timezone ?? 'UTC').trim().slice(0, 64) || 'UTC',
    quiet_hours_enabled:
      patch.quietHoursEnabled !== undefined
        ? Boolean(patch.quietHoursEnabled)
        : current.quiet_hours_enabled ?? false,
    quiet_hours_start: clampInt(patch.quietHoursStart ?? current.quiet_hours_start, 0, 23, 22),
    quiet_hours_end: clampInt(patch.quietHoursEnd ?? current.quiet_hours_end, 0, 23, 7),
    important_alerts_enabled:
      patch.importantAlertsEnabled !== undefined
        ? Boolean(patch.importantAlertsEnabled)
        : current.important_alerts_enabled ?? true,
    storage_warn_pct: warnPct,
    storage_critical_pct: critPct,
    memories_enabled:
      patch.memoriesEnabled !== undefined ? Boolean(patch.memoriesEnabled) : current.memories_enabled ?? true,
    trips_enabled: patch.tripsEnabled !== undefined ? Boolean(patch.tripsEnabled) : current.trips_enabled ?? true,
    location_grouping_enabled:
      patch.locationGroupingEnabled !== undefined
        ? Boolean(patch.locationGroupingEnabled)
        : current.location_grouping_enabled ?? false,
    local_visual_tagging_enabled:
      patch.localVisualTaggingEnabled !== undefined
        ? Boolean(patch.localVisualTaggingEnabled)
        : current.local_visual_tagging_enabled ?? true,
    on_device_nlp_enabled:
      patch.onDeviceNlpEnabled !== undefined
        ? Boolean(patch.onDeviceNlpEnabled)
        : current.on_device_nlp_enabled ?? true,
    local_only_search:
      patch.localOnlySearch !== undefined
        ? Boolean(patch.localOnlySearch)
        : current.local_only_search ?? false,
    search_history_enabled:
      patch.searchHistoryEnabled !== undefined
        ? Boolean(patch.searchHistoryEnabled)
        : current.search_history_enabled ?? true,
    personalization_enabled:
      patch.personalizationEnabled !== undefined
        ? Boolean(patch.personalizationEnabled)
        : current.personalization_enabled ?? true,
    activity_retention_days: clampInt(
      patch.activityRetentionDays ?? current.activity_retention_days,
      7,
      365,
      90
    ),
    updated_at: new Date(),
  };

  await c.updateOne({ user_id: uid }, { $set: nextSet }, { upsert: true });

  // Sync memories opt-out seamlessly with existing memory_prefs without wiping existing exclusions
  if (patch.memoriesEnabled !== undefined) {
    const memPrefsCol = await col('memory_prefs');
    await memPrefsCol
      .updateOne(
        { user_id: uid },
        { $set: { user_id: uid, disabled: !Boolean(patch.memoriesEnabled), updated_at: new Date() } },
        { upsert: true }
      )
      .catch(() => {});
  }

  return sanitizeDoc(nextSet);
}

/**
 * Deletes all generated intelligence artifacts for a user (trips, briefings, alerts, activity, scores)
 * while leaving all files, folders, albums, and cloud backups 100% untouched.
 */
export async function deleteUserIntelligenceData(userId) {
  const uid = String(userId);
  const targets = [
    'activity_events',
    'detected_trips',
    'intelligence_notifications',
    'daily_briefings',
    'preference_scores',
  ];
  await Promise.all(
    targets.map(async (name) => {
      const c = await col(name);
      await c.deleteMany({ user_id: uid }).catch(() => {});
    })
  );
  return { ok: true, clearedCollections: targets };
}
