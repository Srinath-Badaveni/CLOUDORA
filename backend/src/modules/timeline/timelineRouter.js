import { Router } from 'express';
import { requireAuth } from '../../middleware/auth.js';
import { listTimelineEvents, syncTimelineDelta } from './timelineService.js';

const router = Router();

router.get('/', requireAuth, async (req, res) => {
  try {
    const events = await listTimelineEvents(req.session.userId, {
      sinceMs: Number(req.query.sinceMs || 0),
      moduleName: String(req.query.module || ''),
      limit: Number(req.query.limit || 100),
    });
    return res.json({ events, hasMore: false, nextCursor: null });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load timeline events' });
  }
});

router.post('/sync', requireAuth, async (req, res) => {
  try {
    const { outboxEvents = [], sinceMs = 0 } = req.body || {};
    const result = await syncTimelineDelta(req.session.userId, { outboxEvents, sinceMs });
    return res.json(result);
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Timeline sync failed' });
  }
});

export default router;
