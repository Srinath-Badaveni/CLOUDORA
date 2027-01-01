import { Router } from 'express';
import { col } from '../../db/mongo.js';
import { requireAuth, requireAuthOrAgentDevice } from '../../middleware/auth.js';
import {
  createOrUpdateCapsule,
  inviteCapsuleMember,
  listCapsulesForUser,
  openCapsule,
  revokeCapsuleMember,
  sealCapsule,
} from './capsuleService.js';
import {
  correctCapsule,
  mergeCapsules,
  runAutomaticCapsuleDiscovery,
} from './capsuleIntelligenceService.js';
import { getCapsulePreferences, updateCapsulePreferences } from './capsulePreferencesService.js';
import { listTimelineEvents, syncTimelineDelta } from '../timeline/timelineService.js';

const router = Router();

router.get('/', requireAuth, async (req, res) => {
  try {
    const capsules = await listCapsulesForUser(req.session.userId);
    return res.json({ capsules });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to list capsules' });
  }
});

router.get('/automatic', requireAuth, async (req, res) => {
  try {
    const all = await listCapsulesForUser(req.session.userId);
    const automatic = all.filter((c) => c.is_automatic);
    return res.json({ capsules: automatic });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to load automatic capsules' });
  }
});

router.get('/upcoming', requireAuth, async (req, res) => {
  try {
    const all = await listCapsulesForUser(req.session.userId);
    const upcoming = all.filter((c) => c.state === 'SEALED' || c.state === 'ELIGIBLE');
    return res.json({ capsules: upcoming });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to load upcoming unlocks' });
  }
});

router.get('/timeline', requireAuth, async (req, res) => {
  try {
    const events = await listTimelineEvents(req.session.userId, {
      moduleName: 'capsule',
      limit: Number(req.query.limit || 150),
    });
    return res.json({ events });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to load capsule timeline' });
  }
});

router.get('/settings', requireAuth, async (req, res) => {
  try {
    const settings = await getCapsulePreferences(req.session.userId);
    return res.json({ settings });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load capsule settings' });
  }
});

router.patch('/settings', requireAuth, async (req, res) => {
  try {
    const settings = await updateCapsulePreferences(req.session.userId, req.body || {});
    return res.json({ settings });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to update capsule settings' });
  }
});

router.post('/discovery/sync', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const result = await runAutomaticCapsuleDiscovery(req.authUserId, {
      maxScan: Number(req.body?.maxScan || 2000),
    });
    return res.json(result);
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Capsule discovery failed' });
  }
});

router.post('/sync', requireAuth, async (req, res) => {
  try {
    const { outboxEvents = [], sinceMs = 0 } = req.body || {};
    const syncRes = await syncTimelineDelta(req.session.userId, { outboxEvents, sinceMs });
    const capsules = await listCapsulesForUser(req.session.userId);
    return res.json({ ...syncRes, capsules });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Capsule sync failed' });
  }
});

router.post('/merge', requireAuth, async (req, res) => {
  try {
    const { sourceCapsuleId, targetCapsuleId } = req.body || {};
    if (!sourceCapsuleId || !targetCapsuleId) {
      return res.status(400).json({ error: 'sourceCapsuleId and targetCapsuleId are required' });
    }
    const capsule = await mergeCapsules(req.session.userId, sourceCapsuleId, targetCapsuleId);
    return res.json({ capsule });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Merge failed' });
  }
});

router.post('/', requireAuth, async (req, res) => {
  try {
    const capsule = await createOrUpdateCapsule(req.session.userId, req.body || {});
    return res.status(201).json({ capsule });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to create capsule' });
  }
});

router.get('/:id', requireAuth, async (req, res) => {
  try {
    const all = await listCapsulesForUser(req.session.userId);
    const found = all.find((c) => c.id === req.params.id);
    if (!found) return res.status(404).json({ error: 'Capsule not found' });
    return res.json({ capsule: found });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load capsule' });
  }
});

router.post('/:id/correct', requireAuth, async (req, res) => {
  try {
    const capsule = await correctCapsule(req.session.userId, req.params.id, req.body || {});
    return res.json({ capsule });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to correct capsule' });
  }
});

router.post('/:id/regenerate', requireAuth, async (req, res) => {
  try {
    const result = await runAutomaticCapsuleDiscovery(req.session.userId, { maxScan: 2000 });
    return res.json(result);
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Regeneration failed' });
  }
});

router.post('/:id/seal', requireAuth, async (req, res) => {
  try {
    const capsule = await sealCapsule(req.session.userId, req.params.id, req.body || {});
    return res.json({ capsule });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to seal capsule' });
  }
});

router.post('/:id/invite', requireAuth, async (req, res) => {
  try {
    const member = await inviteCapsuleMember(req.session.userId, req.params.id, req.body || {});
    return res.json({ member });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to invite member' });
  }
});

router.post('/:id/open', requireAuth, async (req, res) => {
  try {
    const out = await openCapsule(req.session.userId, req.params.id, req.body?.unlockProof || {});
    return res.json(out);
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to open capsule' });
  }
});

router.post('/:id/revoke', requireAuth, async (req, res) => {
  try {
    const { targetUserId, reason = '' } = req.body || {};
    await revokeCapsuleMember(req.session.userId, req.params.id, targetUserId, reason);
    return res.json({ ok: true });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to revoke member' });
  }
});

router.get('/:id/events', requireAuth, async (req, res) => {
  try {
    const membersCol = await col('capsule_members');
    const member = await membersCol.findOne({
      capsule_id: req.params.id,
      user_id: req.session.userId,
      status: 'active',
    });
    if (!member) return res.status(403).json({ error: 'Forbidden' });
    const eventsCol = await col('capsule_events');
    const events = await eventsCol
      .find({ capsule_id: req.params.id })
      .sort({ created_at: -1 })
      .limit(100)
      .toArray();
    return res.json({ events });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load capsule events' });
  }
});

export default router;
