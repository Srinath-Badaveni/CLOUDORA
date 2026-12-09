import { Router } from 'express';
import { col } from '../db/mongo.js';
import { requireAuth } from '../middleware/auth.js';
import {
  buildMemoriesForUser,
  buildUserCacheOwnerFilter,
  getUserDeviceIds,
} from '../services/photosService.js';
import { mapCacheRowToDto } from './files.js';
import { isDeviceConnected } from '../ws/agentHub.js';
import {
  deleteUserIntelligenceData,
  getIntelligencePrefs,
  updateIntelligencePrefs,
} from '../services/intelligence/prefsService.js';
import { queryActivityTimeline, recordActivityEvent } from '../services/intelligence/activityService.js';
import { evaluateStorageGuardian } from '../services/intelligence/storageGuardianService.js';
import {
  interactWithNotification,
  listUserNotifications,
} from '../services/intelligence/notificationService.js';
import { getOrGenerateDailyBriefing } from '../services/intelligence/briefingService.js';
import {
  getTripWithItems,
  listTripsForUser,
  mergeTripsForUser,
  splitTripForUser,
  syncClientDetectedTrips,
  updateTrip,
} from '../services/intelligence/tripsService.js';
import { searchMetadataFacets } from '../services/intelligence/nlSearchFilterService.js';
import {
  getUserPreferences,
  recordPreferenceSignal,
  resetUserPreferences,
  updateUserPreferenceControls,
} from '../services/intelligence/preferenceService.js';
import { runIntelligenceSweepForUser } from '../services/intelligence/scheduler.js';

const router = Router();

// GET /api/intelligence/dashboard — Unified real-data overview for Web & Android Intelligence Hub
router.get('/dashboard', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const prefs = await getIntelligencePrefs(userId);
    if (!prefs.enabled) {
      return res.json({
        enabled: false,
        prefs,
        briefing: null,
        guardian: null,
        notifications: [],
        recentMedia: [],
        trips: [],
        memoriesPreview: { onThisDay: [], monthly: [] },
        activitySummary: { byCategory: {}, failures24h: 0, uploads24h: 0 },
      });
    }

    // Run guardian notification emission opportunistically (bounded + deduplicated)
    await runIntelligenceSweepForUser(userId).catch(() => {});

    const [briefing, guardian, notifications, trips, activity, memories] = await Promise.all([
      getOrGenerateDailyBriefing(userId),
      evaluateStorageGuardian(userId),
      listUserNotifications(userId, { limit: 25 }),
      prefs.tripsEnabled ? listTripsForUser(userId, { detectTemporal: true }) : Promise.resolve([]),
      queryActivityTimeline(userId, { limit: 15 }),
      prefs.memoriesEnabled ? buildMemoriesForUser(userId) : Promise.resolve({ onThisDay: [], monthly: [] }),
    ]);

    const devIds = await getUserDeviceIds(userId);
    const ownerFilter = buildUserCacheOwnerFilter(userId, devIds);
    const cacheCol = await col('file_metadata_cache');
    const recentRaw = await cacheCol
      .find({
        ...ownerFilter,
        is_dir: false,
        is_thumb_pack: { $ne: true },
        parent_id: { $ne: '__system' },
        is_deleted: { $ne: true },
        media_kind: { $in: ['photo', 'video'] },
      })
      .sort({ uploaded_at: -1, cached_at: -1 })
      .limit(18)
      .toArray();

    const onlineMap = new Map(devIds.map((id) => [id, isDeviceConnected(id)]));
    const recentMedia = recentRaw.map((r) => mapCacheRowToDto(r, Boolean(onlineMap.get(r.device_id))));

    const pendingActions = [
      ...guardian.findings.map((f) => ({
        id: f.dedupKey,
        priority: f.priority,
        title: f.title,
        subtitle: f.message,
        actionRoute: f.actionRoute || 'cloud',
      })),
      ...(trips.filter((t) => t.status === 'suggested').length > 0
        ? [
            {
              id: 'review_trips',
              priority: 'INFORMATIONAL',
              title: `${trips.filter((t) => t.status === 'suggested').length} trip(s) detected`,
              subtitle: 'Confirm or rename detected trip collections.',
              actionRoute: 'intelligence',
            },
          ]
        : []),
    ];

    return res.json({
      enabled: true,
      prefs,
      briefing,
      guardian,
      notifications,
      recentMedia,
      trips: trips.slice(0, 12),
      memoriesPreview: {
        onThisDayCount: (memories?.onThisDay || []).length,
        monthlyCount: (memories?.monthly || []).length,
        onThisDay: (memories?.onThisDay || []).slice(0, 4).map((m) => ({
          id: m.id,
          title: m.title,
          subtitle: m.subtitle,
          count: m.count,
          coverItem: m.coverItem ? mapCacheRowToDto(m.coverItem, Boolean(onlineMap.get(m.coverItem.device_id))) : null,
        })),
      },
      activitySummary: activity.summary,
      recentActivity: activity.items.slice(0, 10),
      pendingActions,
      recommendations: guardian.recommendations,
      generatedAt: new Date().toISOString(),
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load intelligence dashboard' });
  }
});

// Storage Guardian
router.get('/guardian', requireAuth, async (req, res) => {
  try {
    return res.json(await evaluateStorageGuardian(req.session.userId));
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to evaluate storage health' });
  }
});

// Activity Timeline & Explicit Telemetry
router.get('/activity', requireAuth, async (req, res) => {
  try {
    return res.json(await queryActivityTimeline(req.session.userId, req.query || {}));
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load activity timeline' });
  }
});

router.post('/activity/track', requireAuth, async (req, res) => {
  try {
    const { category, action, status, deviceId, mediaKind, backupStatus, count, sizeBytes, targetId, detail, prefGroup, prefKey, prefDelta } =
      req.body || {};
    const doc = await recordActivityEvent({
      userId: req.session.userId,
      category,
      action,
      status,
      deviceId,
      mediaKind,
      backupStatus,
      count,
      sizeBytes,
      targetId,
      detail,
    });
    if (prefGroup && prefKey) {
      await recordPreferenceSignal(req.session.userId, {
        group: prefGroup,
        key: prefKey,
        delta: Number(prefDelta || 0.15),
      }).catch(() => {});
    }
    return res.json({ ok: true, id: doc?.id || null });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to track activity' });
  }
});

// Notifications
router.get('/notifications', requireAuth, async (req, res) => {
  try {
    const includeDismissed = req.query.includeDismissed === 'true';
    const items = await listUserNotifications(req.session.userId, { includeDismissed });
    return res.json({ notifications: items });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to list notifications' });
  }
});

router.post('/notifications/:id/interact', requireAuth, async (req, res) => {
  try {
    const updated = await interactWithNotification(req.session.userId, req.params.id, req.body?.action || 'read');
    if (!updated) return res.status(404).json({ error: 'Notification not found' });
    return res.json({ ok: true, notification: updated });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to update notification' });
  }
});

// Daily Briefing
router.get('/briefing', requireAuth, async (req, res) => {
  try {
    return res.json(await getOrGenerateDailyBriefing(req.session.userId));
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to generate daily briefing' });
  }
});

router.post('/briefing/refresh', requireAuth, async (req, res) => {
  try {
    return res.json(await getOrGenerateDailyBriefing(req.session.userId, { forceRefresh: true }));
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to refresh daily briefing' });
  }
});

// Trip Detection & Management (Zero-Knowledge E2EE Trip Envelopes)
router.get('/trips', requireAuth, async (req, res) => {
  try {
    const trips = await listTripsForUser(req.session.userId, {
      includeDismissed: req.query.includeDismissed === 'true',
      detectTemporal: req.query.detect !== 'false',
    });
    return res.json({ trips });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load trips' });
  }
});

router.post('/trips/sync', requireAuth, async (req, res) => {
  try {
    const result = await syncClientDetectedTrips(req.session.userId, req.body?.trips || []);
    return res.json({ ok: true, ...result });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to sync detected trips' });
  }
});

router.get('/trips/:id', requireAuth, async (req, res) => {
  try {
    const data = await getTripWithItems(req.session.userId, req.params.id);
    if (!data) return res.status(404).json({ error: 'Trip not found' });
    return res.json(data);
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load trip gallery' });
  }
});

router.patch('/trips/:id', requireAuth, async (req, res) => {
  try {
    const updated = await updateTrip(req.session.userId, req.params.id, req.body || {});
    if (!updated) return res.status(404).json({ error: 'Trip not found' });
    await recordActivityEvent({
      userId: req.session.userId,
      category: 'trip',
      action: req.body?.status === 'confirmed' ? 'trip_confirmed' : req.body?.status === 'dismissed' ? 'trip_dismissed' : 'trip_updated',
      targetId: updated.id,
    }).catch(() => {});
    return res.json({ ok: true, trip: updated });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to update trip' });
  }
});

router.post('/trips/merge', requireAuth, async (req, res) => {
  try {
    const trip = await mergeTripsForUser(req.session.userId, req.body?.tripIds || [], req.body?.encryptedTripMeta || null);
    return res.json({ ok: true, trip });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to merge trips' });
  }
});

router.post('/trips/:id/split', requireAuth, async (req, res) => {
  try {
    const out = await splitTripForUser(req.session.userId, req.params.id, req.body || {});
    return res.json({ ok: true, ...out });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to split trip' });
  }
});

// Zero-knowledge Search Facets (for NL queries: size, backup status, date ranges, types)
router.get('/search', requireAuth, async (req, res) => {
  try {
    return res.json(await searchMetadataFacets(req.session.userId, req.query || {}));
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Metadata search failed' });
  }
});

// Learned Preferences & Transparency Controls
router.get('/preferences', requireAuth, async (req, res) => {
  try {
    return res.json(await getUserPreferences(req.session.userId));
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load learned preferences' });
  }
});

router.patch('/preferences', requireAuth, async (req, res) => {
  try {
    return res.json(await updateUserPreferenceControls(req.session.userId, req.body || {}));
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to update preferences' });
  }
});

router.post('/preferences/reset', requireAuth, async (req, res) => {
  try {
    return res.json({ ok: true, preferences: await resetUserPreferences(req.session.userId) });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to reset preferences' });
  }
});

// Intelligence Settings & Opt-Out Wipe
router.get('/settings', requireAuth, async (req, res) => {
  try {
    return res.json(await getIntelligencePrefs(req.session.userId));
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load settings' });
  }
});

router.patch('/settings', requireAuth, async (req, res) => {
  try {
    return res.json(await updateIntelligencePrefs(req.session.userId, req.body || {}));
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to update settings' });
  }
});

router.delete('/data', requireAuth, async (req, res) => {
  try {
    const out = await deleteUserIntelligenceData(req.session.userId);
    return res.json(out);
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to delete intelligence data' });
  }
});

export default router;
