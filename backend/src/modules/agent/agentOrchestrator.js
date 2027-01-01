import crypto from 'node:crypto';
import { col } from '../../db/mongo.js';
import { ModelRouter } from '../../../../ai/providers/aiProvider.js';
import { validateAndRunTool } from './toolRegistry.js';
import { recordStructuredMemory, searchMemories } from './memoryManager.js';
import { createAutomation } from '../automation/automationService.js';

const modelRouter = new ModelRouter();

export class AuditLogger {
  static async log(userId, eventType, details = {}) {
    const auditCol = await col('agent_audit_logs');
    await auditCol.insertOne({
      id: `aaud_${crypto.randomUUID()}`,
      user_id: userId,
      event_type: eventType,
      details,
      created_at: new Date(),
    });
  }
}

export class TaskPlanner {
  static buildPlan(classified, cleanText) {
    const steps = [];
    switch (classified.intent) {
      case 'DESTRUCTIVE_ACTION':
        steps.push({ toolName: 'storage.delete_items', args: { query: cleanText, entryIds: [] } });
        break;
      case 'CAPSULE_CREATE':
        steps.push({ toolName: 'media.search', args: { query: cleanText, entities: classified.entities } });
        steps.push({
          toolName: 'capsule.create_draft',
          args: { title: cleanText.slice(0, 80), capsuleType: 'FUTURE_SELF' },
        });
        break;
      case 'CAPSULE_QUERY':
        steps.push({ toolName: 'capsule.list', args: {} });
        break;
      case 'FIND_DUPLICATES':
        steps.push({ toolName: 'media.find_duplicates', args: { query: cleanText, entities: classified.entities } });
        break;
      case 'DEVICE_STATUS':
        steps.push({ toolName: 'devices.status', args: {} });
        break;
      case 'STORAGE_STATUS':
        steps.push({ toolName: 'storage.summary', args: {} });
        break;
      case 'TIMELINE_SUMMARY':
        steps.push({ toolName: 'timeline.summary', args: { limit: 30 } });
        steps.push({ toolName: 'media.search', args: { query: cleanText, entities: classified.entities } });
        break;
      case 'PRODUCTIVITY_PLAN':
        steps.push({ toolName: 'productivity.list_tasks', args: {} });
        steps.push({ toolName: 'timeline.summary', args: { limit: 15 } });
        break;
      case 'FILE_SEARCH':
        steps.push({ toolName: 'documents.search', args: { query: cleanText, entities: classified.entities } });
        break;
      case 'HOLISTIC_BRIEFING':
        steps.push({ toolName: 'devices.status', args: {} });
        steps.push({ toolName: 'storage.summary', args: {} });
        steps.push({ toolName: 'timeline.summary', args: { limit: 20 } });
        break;
      default:
        steps.push({ toolName: 'media.search', args: { query: cleanText, entities: classified.entities } });
        break;
    }
    return steps;
  }
}

export class ResultVerifier {
  static normalizeToolResult(toolName, rawResult) {
    if (Array.isArray(rawResult)) {
      return rawResult.map((x) => ({
        id: x.id || x.entry_id || '',
        sourceType: x.sourceType || x.capsule_type || x.status || toolName.split('.')[0],
        title: x.title || x.name || x.public_summary || x.encrypted_summary || x.id || 'Record',
        subtitle: x.subtitle || (x.battery_pct != null ? `Battery ${x.battery_pct}% · ${x.status}` : ''),
        ref: x.ref || null,
      }));
    }
    if (rawResult && typeof rawResult === 'object') {
      if ('failedJobsCount' in rawResult) {
        return [
          {
            id: 'storage_summary',
            sourceType: 'storage',
            title: `Failed jobs: ${rawResult.failedJobsCount ?? 0} · Volumes: ${(rawResult.volumes || []).length}`,
            subtitle: rawResult.failedJobsCount > 0 ? 'Action needed on failed transfers' : 'All backup jobs healthy',
          },
        ];
      }
      if (rawResult.id) {
        return [
          {
            id: rawResult.id,
            sourceType: toolName.split('.')[0],
            title: rawResult.title || rawResult.name || rawResult.id,
            subtitle: rawResult.state || rawResult.status || 'Verified',
          },
        ];
      }
    }
    return [];
  }
}

export async function createOrListSessions(userId, { title } = {}) {
  const sessCol = await col('agent_sessions');
  if (title != null) {
    const id = `asess_${crypto.randomUUID()}`;
    const now = new Date();
    const doc = {
      id,
      user_id: userId,
      title: String(title || 'Personal Assistant').slice(0, 120),
      context: { lastLocation: null, lastMediaKind: null },
      created_at: now,
      updated_at: now,
    };
    await sessCol.insertOne(doc);
    return doc;
  }
  return sessCol.find({ user_id: userId }).sort({ updated_at: -1 }).limit(50).toArray();
}

export async function createPlanForSession(userId, sessionId, goalText) {
  const sessCol = await col('agent_sessions');
  const session = await sessCol.findOne({ id: sessionId, user_id: userId });
  if (!session) throw Object.assign(new Error('Agent session not found'), { status: 404 });
  const { provider } = modelRouter.selectProvider({ userId, cloudAiConsent: false });
  const classified = await provider.classifyIntent(goalText, session.context || {});
  const steps = TaskPlanner.buildPlan(classified, String(goalText || '').trim());
  return { sessionId, intent: classified.intent, entities: classified.entities, steps };
}

export async function getActionById(userId, actionId) {
  const actionsCol = await col('agent_actions');
  const action = await actionsCol.findOne({ id: String(actionId), user_id: userId });
  if (!action) throw Object.assign(new Error('Action not found'), { status: 404 });
  return action;
}

export async function handleUserMessage(
  userId,
  sessionId,
  userText,
  { isVoice = false, cloudAiConsent = false, idempotencyKey = '' } = {}
) {
  const sessCol = await col('agent_sessions');
  const msgCol = await col('agent_messages');
  const actionsCol = await col('agent_actions');

  const session = await sessCol.findOne({ id: sessionId, user_id: userId });
  if (!session) throw Object.assign(new Error('Agent session not found'), { status: 404 });

  const cleanText = String(userText || '').trim();
  if (!cleanText) throw Object.assign(new Error('Message text is required'), { status: 400 });

  const { provider, mode } = modelRouter.selectProvider({ userId, cloudAiConsent });
  const classified = await provider.classifyIntent(cleanText, session.context || {});

  await msgCol.insertOne({
    id: `amsg_${crypto.randomUUID()}`,
    session_id: sessionId,
    user_id: userId,
    role: 'user',
    is_voice: Boolean(isVoice),
    text: cleanText,
    created_at: new Date(),
  });

  const nextContext = {
    lastLocation: classified.entities?.location || session.context?.lastLocation || null,
    lastMediaKind: classified.entities?.mediaKind || session.context?.lastMediaKind || null,
  };
  await sessCol.updateOne({ id: sessionId }, { $set: { context: nextContext, updated_at: new Date() } });

  const relevantMemories = await searchMemories(userId, { query: cleanText, limit: 5 });
  const proposedActions = [];
  const retrievedItems = [];

  if (classified.intent === 'CREATE_AUTOMATION') {
    const auto = await createAutomation(userId, { naturalLanguage: cleanText });
    retrievedItems.push({ id: auto.id, sourceType: 'automation', title: auto.name, subtitle: `${auto.trigger_type} · ${auto.status}` });
  } else if (classified.intent === 'MEMORY_RECALL') {
    const mems = await searchMemories(userId, { query: cleanText, limit: 15 });
    for (const m of mems) {
      retrievedItems.push({ id: m.id, sourceType: `memory:${m.category}`, title: m.encrypted_summary });
    }
  } else {
    const planSteps = TaskPlanner.buildPlan(classified, cleanText);
    for (let idx = 0; idx < planSteps.length; idx++) {
      const step = planSteps[idx];
      const idem =
        idempotencyKey
          ? `${idempotencyKey}:${idx}`
          : `${sessionId}:${step.toolName}:${crypto.createHash('sha256').update(cleanText).digest('hex').slice(0, 12)}:${idx}`;
      const existingAction = await actionsCol.findOne({ user_id: userId, idempotency_key: idem });

      let execRes;
      let status = 'EXECUTING';
      try {
        execRes = await validateAndRunTool(userId, step.toolName, step.args, { approvedByUser: false });
        status = execRes.status; // WAITING_FOR_APPROVAL | COMPLETED
      } catch (err) {
        status = 'FAILED';
        execRes = {
          status: 'FAILED',
          requiresApproval: false,
          namespace: step.toolName.split('.')[0],
          error: err.message,
        };
      }

      const actionId = existingAction?.id || `aact_${crypto.randomUUID()}`;
      const actionDoc = {
        id: actionId,
        session_id: sessionId,
        user_id: userId,
        tool_name: step.toolName,
        namespace: execRes.namespace,
        args: step.args,
        status,
        requires_approval: Boolean(execRes.requiresApproval),
        error: execRes.error || null,
        idempotency_key: idem,
        created_at: existingAction?.created_at || new Date(),
        updated_at: new Date(),
      };
      await actionsCol.updateOne({ id: actionId }, { $set: actionDoc }, { upsert: true });
      proposedActions.push(actionDoc);

      if (execRes.status === 'COMPLETED') {
        const normalized = ResultVerifier.normalizeToolResult(step.toolName, execRes.result);
        retrievedItems.push(...normalized);
      }
    }
  }

  const reply = await provider.generateResponse({
    userText: cleanText,
    intent: classified.intent,
    retrievedItems,
    actions: proposedActions,
    memories: relevantMemories,
  });

  await msgCol.insertOne({
    id: `amsg_${crypto.randomUUID()}`,
    session_id: sessionId,
    user_id: userId,
    role: 'assistant',
    text: reply.text,
    grounding: reply.grounding,
    provider: reply.provider,
    processing_mode: mode,
    retrieved_refs: retrievedItems.slice(0, 15),
    created_at: new Date(),
  });

  if (retrievedItems.length > 0) {
    await recordStructuredMemory({
      userId,
      category: 'CONVERSATIONAL',
      entityId: sessionId,
      summary: `Asked "${cleanText.slice(0, 80)}" -> ${retrievedItems.length} verified matches`,
      importance: 0.55,
    });
  }

  await AuditLogger.log(userId, 'AGENT_TURN', {
    sessionId,
    intent: classified.intent,
    tools: proposedActions.map((a) => a.tool_name),
    resultCount: retrievedItems.length,
    mode,
  });

  return {
    reply,
    intent: classified.intent,
    entities: classified.entities,
    processingMode: mode,
    retrievedItems,
    proposedActions,
  };
}

export async function approveOrRejectAction(userId, actionId, approved) {
  const actionsCol = await col('agent_actions');
  const action = await actionsCol.findOne({ id: String(actionId), user_id: userId });
  if (!action) throw Object.assign(new Error('Action not found'), { status: 404 });
  if (action.status !== 'WAITING_FOR_APPROVAL') {
    return { action, executionResult: null };
  }
  if (!approved) {
    await actionsCol.updateOne(
      { id: action.id },
      { $set: { status: 'CANCELLED', updated_at: new Date() } }
    );
    await AuditLogger.log(userId, 'ACTION_REJECTED', { actionId: action.id, toolName: action.tool_name });
    return { action: await actionsCol.findOne({ id: action.id }), executionResult: null };
  }
  const execRes = await validateAndRunTool(userId, action.tool_name, action.args || {}, { approvedByUser: true });
  await actionsCol.updateOne(
    { id: action.id },
    { $set: { status: execRes.status, result: execRes.result, updated_at: new Date() } }
  );
  await AuditLogger.log(userId, 'ACTION_APPROVED_AND_EXECUTED', { actionId: action.id, toolName: action.tool_name });
  return { action: await actionsCol.findOne({ id: action.id }), executionResult: execRes.result };
}
