import { Router } from 'express';
import { col } from '../../db/mongo.js';
import { requireAuth } from '../../middleware/auth.js';
import {
  approveOrRejectAction,
  createOrListSessions,
  createPlanForSession,
  getActionById,
  handleUserMessage,
} from './agentOrchestrator.js';
import { REGISTERED_TOOLS } from './toolRegistry.js';
import { getToolPermissionsForUser, setToolPermission } from '../permissions/permissionService.js';
import { deleteMemory, recordStructuredMemory, searchMemories } from './memoryManager.js';
import { indexKnowledgeEntity, searchPersonalKnowledge } from './knowledgeEngine.js';
import automationRouter from '../automation/automationRouter.js';

const router = Router();

router.use('/automations', automationRouter);

router.post('/sessions', requireAuth, async (req, res) => {
  try {
    const session = await createOrListSessions(req.session.userId, { title: req.body?.title || 'Personal Assistant' });
    return res.status(201).json({ session });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to create session' });
  }
});

router.get('/sessions', requireAuth, async (req, res) => {
  try {
    const sessions = await createOrListSessions(req.session.userId);
    return res.json({ sessions });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to list sessions' });
  }
});

router.get('/sessions/:id', requireAuth, async (req, res) => {
  try {
    const sessCol = await col('agent_sessions');
    const msgCol = await col('agent_messages');
    const session = await sessCol.findOne({ id: req.params.id, user_id: req.session.userId });
    if (!session) return res.status(404).json({ error: 'Session not found' });
    const messages = await msgCol.find({ session_id: session.id, user_id: req.session.userId }).sort({ created_at: 1 }).limit(200).toArray();
    return res.json({ session, messages });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load session' });
  }
});

router.post('/sessions/:id/messages', requireAuth, async (req, res) => {
  try {
    const out = await handleUserMessage(req.session.userId, req.params.id, req.body?.message, {
      isVoice: false,
      cloudAiConsent: Boolean(req.body?.cloudAiConsent),
      idempotencyKey: String(req.headers['x-idempotency-key'] || ''),
    });
    return res.json(out);
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Message failed' });
  }
});

router.post('/sessions/:id/voice', requireAuth, async (req, res) => {
  try {
    const out = await handleUserMessage(req.session.userId, req.params.id, req.body?.transcript || req.body?.message, {
      isVoice: true,
      cloudAiConsent: Boolean(req.body?.cloudAiConsent),
      idempotencyKey: String(req.headers['x-idempotency-key'] || ''),
    });
    return res.json(out);
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Voice message failed' });
  }
});

router.post('/sessions/:id/plan', requireAuth, async (req, res) => {
  try {
    const plan = await createPlanForSession(req.session.userId, req.params.id, req.body?.goal || req.body?.message);
    return res.json({ plan });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to plan task' });
  }
});

router.post('/chat', requireAuth, async (req, res) => {
  try {
    let sid = String(req.body?.sessionId || '');
    if (!sid) {
      const s = await createOrListSessions(req.session.userId, { title: 'Quick Chat' });
      sid = s.id;
    }
    const out = await handleUserMessage(req.session.userId, sid, req.body?.message, {
      cloudAiConsent: Boolean(req.body?.cloudAiConsent),
    });
    return res.json({ sessionId: sid, ...out });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Chat failed' });
  }
});

router.get('/actions', requireAuth, async (req, res) => {
  try {
    const actionsCol = await col('agent_actions');
    const actions = await actionsCol.find({ user_id: req.session.userId }).sort({ created_at: -1 }).limit(100).toArray();
    return res.json({ actions });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load actions' });
  }
});

router.get('/actions/:id', requireAuth, async (req, res) => {
  try {
    const action = await getActionById(req.session.userId, req.params.id);
    return res.json({ action });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to load action' });
  }
});

router.post('/actions/:id/approve', requireAuth, async (req, res) => {
  try {
    const approved = req.body?.approved !== false;
    const out = await approveOrRejectAction(req.session.userId, req.params.id, approved);
    return res.json(out);
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Action approval failed' });
  }
});

router.post('/actions/:id/reject', requireAuth, async (req, res) => {
  try {
    const out = await approveOrRejectAction(req.session.userId, req.params.id, false);
    return res.json(out);
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Action reject failed' });
  }
});

router.post('/actions/:id/cancel', requireAuth, async (req, res) => {
  try {
    const out = await approveOrRejectAction(req.session.userId, req.params.id, false);
    return res.json(out);
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Action cancel failed' });
  }
});

router.get('/tools', requireAuth, async (_req, res) => {
  const tools = Object.entries(REGISTERED_TOOLS).map(([name, t]) => ({
    name,
    namespace: t.namespace,
    level: t.level,
    isDestructive: t.isDestructive,
    description: t.description,
  }));
  return res.json({ tools });
});

router.get('/permissions', requireAuth, async (req, res) => {
  try {
    const permissions = await getToolPermissionsForUser(req.session.userId);
    return res.json({ permissions });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load permissions' });
  }
});

router.put('/permissions/:namespace', requireAuth, async (req, res) => {
  try {
    const permission = await setToolPermission(req.session.userId, req.params.namespace, req.body || {});
    return res.json({ permission });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to update permission' });
  }
});

router.patch('/permissions/:id', requireAuth, async (req, res) => {
  try {
    const permission = await setToolPermission(req.session.userId, req.params.id, req.body || {});
    return res.json({ permission });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to update permission' });
  }
});

router.get('/memories', requireAuth, async (req, res) => {
  try {
    const memories = await searchMemories(req.session.userId, {
      query: String(req.query.q || ''),
      category: String(req.query.category || ''),
    });
    return res.json({ memories });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load memories' });
  }
});

router.post('/memories/search', requireAuth, async (req, res) => {
  try {
    const memories = await searchMemories(req.session.userId, {
      query: String(req.body?.query || ''),
      category: String(req.body?.category || ''),
    });
    return res.json({ memories });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Memory search failed' });
  }
});

router.post('/memories', requireAuth, async (req, res) => {
  try {
    const memory = await recordStructuredMemory({ userId: req.session.userId, ...(req.body || {}) });
    return res.status(201).json({ memory });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Memory save failed' });
  }
});

router.delete('/memories/:id', requireAuth, async (req, res) => {
  try {
    await deleteMemory(req.session.userId, req.params.id);
    return res.json({ ok: true });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Memory delete failed' });
  }
});

router.post('/knowledge/search', requireAuth, async (req, res) => {
  try {
    const items = await searchPersonalKnowledge(req.session.userId, { query: String(req.body?.query || '') });
    return res.json({ items });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Knowledge search failed' });
  }
});

router.post('/knowledge/index', requireAuth, async (req, res) => {
  try {
    const indexed = await indexKnowledgeEntity(req.session.userId, req.body || {});
    return res.status(201).json({ indexed });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Knowledge index failed' });
  }
});

router.get('/audit', requireAuth, async (req, res) => {
  try {
    const auditCol = await col('agent_audit_logs');
    const logs = await auditCol.find({ user_id: req.session.userId }).sort({ created_at: -1 }).limit(100).toArray();
    return res.json({ logs });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load audit logs' });
  }
});

export default router;
