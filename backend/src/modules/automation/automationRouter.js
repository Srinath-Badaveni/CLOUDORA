import { Router } from 'express';
import { col } from '../../db/mongo.js';
import { requireAuth } from '../../middleware/auth.js';
import { createAutomation, listAutomations, setAutomationStatus, updateAutomation } from './automationService.js';

const router = Router();

router.get('/', requireAuth, async (req, res) => {
  try {
    const automations = await listAutomations(req.session.userId);
    return res.json({ automations });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to list automations' });
  }
});

router.post('/', requireAuth, async (req, res) => {
  try {
    const automation = await createAutomation(req.session.userId, req.body || {});
    return res.status(201).json({ automation });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to create automation' });
  }
});

router.patch('/:id', requireAuth, async (req, res) => {
  try {
    const automation = await updateAutomation(req.session.userId, req.params.id, req.body || {});
    if (!automation) return res.status(404).json({ error: 'Automation not found' });
    return res.json({ automation });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to update automation' });
  }
});

router.post('/:id/pause', requireAuth, async (req, res) => {
  try {
    const automation = await setAutomationStatus(req.session.userId, req.params.id, 'PAUSED');
    return res.json({ automation });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to pause automation' });
  }
});

router.post('/:id/resume', requireAuth, async (req, res) => {
  try {
    const automation = await setAutomationStatus(req.session.userId, req.params.id, 'ACTIVE');
    return res.json({ automation });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to resume automation' });
  }
});

router.get('/:id/runs', requireAuth, async (req, res) => {
  try {
    const runsCol = await col('agent_automation_runs');
    const runs = await runsCol
      .find({ automation_id: req.params.id, user_id: req.session.userId })
      .sort({ started_at: -1 })
      .limit(50)
      .toArray();
    return res.json({ runs });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load runs' });
  }
});

export default router;
