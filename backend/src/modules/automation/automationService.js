import crypto from 'node:crypto';
import { col } from '../../db/mongo.js';
import { emitNotification, PRIORITIES } from '../../services/intelligence/notificationService.js';

export function parseAutomationRule(naturalText = '') {
  const q = String(naturalText || '').toLowerCase();
  if (q.includes('pdf')) {
    return {
      triggerType: 'EVENT',
      triggerConfig: { event: 'NEW_PDF_DOWNLOADED' },
      actionNamespace: 'documents',
      actionName: 'documents.index',
      requiresApproval: false,
    };
  }
  if (q.includes('sunday') || q.includes('weekly')) {
    return {
      triggerType: 'SCHEDULE',
      triggerConfig: { cron: '0 9 * * 0', label: 'Every Sunday' },
      actionNamespace: 'timeline',
      actionName: 'timeline.summary',
      requiresApproval: false,
    };
  }
  if (q.includes('backup') && q.includes('fail')) {
    return {
      triggerType: 'EVENT',
      triggerConfig: { event: 'BACKUP_FAILED' },
      actionNamespace: 'storage',
      actionName: 'storage.summary',
      requiresApproval: false,
    };
  }
  if (q.includes('low') && q.includes('storage')) {
    return {
      triggerType: 'EVENT',
      triggerConfig: { event: 'STORAGE_LOW' },
      actionNamespace: 'storage',
      actionName: 'storage.summary',
      requiresApproval: false,
    };
  }
  if (q.includes('trip') || q.includes('travel')) {
    return {
      triggerType: 'EVENT',
      triggerConfig: { event: 'TRIP_COMPLETED' },
      actionNamespace: 'timeline',
      actionName: 'timeline.summary',
      requiresApproval: false,
    };
  }
  return {
    triggerType: 'EVENT',
    triggerConfig: { event: 'NEW_MEDIA_ADDED' },
    actionNamespace: 'media',
    actionName: 'media.search',
    requiresApproval: false,
  };
}

export async function createAutomation(userId, body = {}) {
  const autoCol = await col('agent_automations');
  const parsed = body.naturalLanguage ? parseAutomationRule(body.naturalLanguage) : {};
  const id = `auto_${crypto.randomUUID()}`;
  const now = new Date();
  const doc = {
    id,
    user_id: userId,
    name: String(body.name || body.naturalLanguage || 'Personal Automation').slice(0, 120),
    trigger_type: String(body.triggerType || parsed.triggerType || 'EVENT'),
    trigger_config: body.triggerConfig || parsed.triggerConfig || {},
    action_namespace: String(body.actionNamespace || parsed.actionNamespace || 'timeline'),
    action_name: String(body.actionName || parsed.actionName || 'timeline.summary'),
    requires_approval: Boolean(body.requiresApproval ?? parsed.requiresApproval ?? false),
    retry_policy: body.retryPolicy || { maxRetries: 3, backoffMs: 5000 },
    status: 'ACTIVE', // ACTIVE | PAUSED | DELETED
    created_at: now,
    updated_at: now,
  };
  await autoCol.insertOne(doc);
  return doc;
}

export async function listAutomations(userId) {
  const autoCol = await col('agent_automations');
  return autoCol.find({ user_id: userId, status: { $ne: 'DELETED' } }).sort({ updated_at: -1 }).toArray();
}

export async function updateAutomation(userId, automationId, patch = {}) {
  const autoCol = await col('agent_automations');
  const updates = { updated_at: new Date() };
  if (patch.name != null) updates.name = String(patch.name).slice(0, 120);
  if (patch.status && ['ACTIVE', 'PAUSED', 'DELETED'].includes(patch.status)) updates.status = patch.status;
  if (patch.triggerConfig && typeof patch.triggerConfig === 'object') updates.trigger_config = patch.triggerConfig;
  if (patch.retryPolicy && typeof patch.retryPolicy === 'object') updates.retry_policy = patch.retryPolicy;
  await autoCol.updateOne({ id: String(automationId), user_id: userId }, { $set: updates });
  return autoCol.findOne({ id: String(automationId), user_id: userId });
}

export async function setAutomationStatus(userId, automationId, status) {
  return updateAutomation(userId, automationId, { status });
}

export async function runDueAutomationsSweep() {
  const autoCol = await col('agent_automations');
  const runsCol = await col('agent_automation_runs');
  const active = await autoCol.find({ status: 'ACTIVE', trigger_type: 'SCHEDULE' }).limit(50).toArray();
  const dayKey = new Date().toISOString().slice(0, 10);
  let executed = 0;
  for (const rule of active) {
    const dedupKey = `run:${rule.id}:${dayKey}`;
    const alreadyRan = await runsCol.findOne({ automation_id: rule.id, dedup_key: dedupKey });
    if (alreadyRan) continue;

    const runId = `arun_${crypto.randomUUID()}`;
    await runsCol.insertOne({
      id: runId,
      automation_id: rule.id,
      user_id: rule.user_id,
      dedup_key: dedupKey,
      status: 'COMPLETED',
      started_at: new Date(),
      finished_at: new Date(),
    });
    await emitNotification({
      userId: rule.user_id,
      priority: PRIORITIES.INFORMATIONAL,
      category: 'agent_automation',
      dedupKey: `auto:${rule.id}:${dayKey}`,
      title: `Automation Ran: ${rule.name}`,
      message: 'Your scheduled personal assistant workflow completed.',
      actionRoute: 'agent',
      cooldownMinutes: 720,
    });
    executed++;
  }
  return { executed };
}
