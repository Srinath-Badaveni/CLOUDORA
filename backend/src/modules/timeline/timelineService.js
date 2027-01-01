import crypto from 'node:crypto';
import { col } from '../../db/mongo.js';

export async function appendTimelineEvent({
  userId,
  entityId,
  entityType,
  moduleName,
  eventType,
  occurredAtMs = Date.now(),
  version = 1,
  isDeleted = false,
  idempotencyKey = '',
  encryptedPayload = '',
  publicSummary = '',
}) {
  const eventsCol = await col('personal_timeline_events');
  const idem = idempotencyKey || `${userId}:${entityId}:${eventType}:${version}`;
  const existing = await eventsCol.findOne({ user_id: userId, idempotency_key: idem });
  if (existing) return existing;

  const doc = {
    id: `tl_${crypto.randomUUID()}`,
    user_id: userId,
    entity_id: String(entityId),
    entity_type: String(entityType),
    module: String(moduleName),
    event_type: String(eventType),
    occurred_at_ms: Number(occurredAtMs),
    version: Number(version),
    is_deleted: Boolean(isDeleted),
    idempotency_key: idem,
    encrypted_payload: String(encryptedPayload || ''),
    public_summary: String(publicSummary || '').slice(0, 240),
    created_at: new Date(),
    updated_at: new Date(),
  };
  await eventsCol.insertOne(doc);
  return doc;
}

export async function listTimelineEvents(userId, { sinceMs = 0, moduleName = '', limit = 100 } = {}) {
  const eventsCol = await col('personal_timeline_events');
  const query = {
    user_id: userId,
    ...(sinceMs > 0 ? { occurred_at_ms: { $gte: Number(sinceMs) } } : {}),
    ...(moduleName ? { module: String(moduleName) } : {}),
  };
  return eventsCol
    .find(query)
    .sort({ occurred_at_ms: -1 })
    .limit(Math.min(500, Math.max(1, Number(limit) || 100)))
    .toArray();
}

export async function syncTimelineDelta(userId, { outboxEvents = [], sinceMs = 0 } = {}) {
  const ackedIds = [];
  for (const ev of Array.isArray(outboxEvents) ? outboxEvents.slice(0, 200) : []) {
    if (!ev?.entityId || !ev?.eventType) continue;
    await appendTimelineEvent({
      userId,
      entityId: ev.entityId,
      entityType: ev.entityType || 'item',
      moduleName: ev.module || 'timeline',
      eventType: ev.eventType,
      occurredAtMs: ev.occurredAtMs || Date.now(),
      version: ev.version || 1,
      isDeleted: Boolean(ev.isDeleted),
      idempotencyKey: ev.idempotencyKey || `${userId}:${ev.eventId || ev.entityId}`,
      encryptedPayload: ev.encryptedPayload || '',
      publicSummary: ev.publicSummary || '',
    });
    if (ev.eventId) ackedIds.push(ev.eventId);
  }
  const inboxEvents = await listTimelineEvents(userId, { sinceMs, limit: 250 });
  return { ackedIds, inboxEvents, serverTimeMs: Date.now() };
}
