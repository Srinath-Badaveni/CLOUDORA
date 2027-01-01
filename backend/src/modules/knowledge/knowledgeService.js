import crypto from 'node:crypto';
import { col } from '../../db/mongo.js';

/**
 * Personal Knowledge Graph store (encrypted/metadata-only).
 * Links stable entity IDs across media, capsules, places, trips, and agent memories.
 */
export async function upsertKnowledgeMemory({
  userId,
  entityId,
  entityType,
  relation = 'related_to',
  targetId = '',
  encryptedSummary = '',
  tags = [],
  occurredAtMs = Date.now(),
}) {
  const memCol = await col('agent_memories');
  const key = `${userId}:${entityId}:${relation}:${targetId}`;
  const now = new Date();
  await memCol.updateOne(
    { user_id: userId, relation_key: key },
    {
      $set: {
        entity_id: String(entityId),
        entity_type: String(entityType),
        relation: String(relation),
        target_id: String(targetId),
        encrypted_summary: String(encryptedSummary || ''),
        tags: Array.isArray(tags) ? tags.slice(0, 20).map(String) : [],
        occurred_at_ms: Number(occurredAtMs),
        updated_at: now,
      },
      $setOnInsert: {
        id: `mem_${crypto.randomUUID()}`,
        user_id: userId,
        relation_key: key,
        created_at: now,
      },
    },
    { upsert: true }
  );
}

export async function queryKnowledgeByEntity(userId, entityId, limit = 50) {
  const memCol = await col('agent_memories');
  return memCol
    .find({
      user_id: userId,
      $or: [{ entity_id: String(entityId) }, { target_id: String(entityId) }],
    })
    .sort({ occurred_at_ms: -1 })
    .limit(Math.min(200, Number(limit) || 50))
    .toArray();
}
