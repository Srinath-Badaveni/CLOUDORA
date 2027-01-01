import crypto from 'node:crypto';
import { col } from '../../db/mongo.js';

export const MEMORY_CATEGORIES = new Set(['PROFILE', 'PROJECT', 'CONVERSATIONAL', 'ACTIVITY', 'WORKFLOW']);

const SECRET_FILTER = /(ark|vrk|fek|mek|master_?key|private_?key|password|passphrase|api_?key)/gi;

export function scoreMemoryImportance(category, summary = '', explicitScore = null) {
  if (typeof explicitScore === 'number' && !Number.isNaN(explicitScore)) {
    return Math.min(1, Math.max(0, explicitScore));
  }
  const base =
    category === 'PROFILE' ? 0.85 :
    category === 'PROJECT' ? 0.8 :
    category === 'WORKFLOW' ? 0.75 :
    category === 'ACTIVITY' ? 0.65 : 0.5;
  const lenBonus = String(summary).length > 40 ? 0.05 : 0;
  return Math.min(1, base + lenBonus);
}

export async function recordStructuredMemory({
  userId,
  category = 'CONVERSATIONAL',
  entityId = '',
  targetId = '',
  relation = 'related_to',
  summary,
  importance = null,
  tags = [],
  ttlDays = null,
}) {
  if (!summary || String(summary).trim().length < 4) return null;
  const cat = MEMORY_CATEGORIES.has(String(category).toUpperCase())
    ? String(category).toUpperCase()
    : 'CONVERSATIONAL';
  const memCol = await col('agent_memories');
  const cleanSummary = String(summary).replace(SECRET_FILTER, '[REDACTED]').trim().slice(0, 400);
  const relKey = `mem:${userId}:${cat}:${entityId || cleanSummary.toLowerCase().slice(0, 48)}`;
  const now = new Date();
  const effectiveTtlDays = ttlDays ?? (cat === 'CONVERSATIONAL' ? 90 : null);
  const expiresAt = effectiveTtlDays ? new Date(now.getTime() + effectiveTtlDays * 24 * 60 * 60 * 1000) : null;

  await memCol.updateOne(
    { user_id: userId, relation_key: relKey },
    {
      $set: {
        category: cat,
        entity_id: String(entityId || ''),
        target_id: String(targetId || ''),
        relation: String(relation || 'related_to'),
        encrypted_summary: cleanSummary,
        importance: scoreMemoryImportance(cat, cleanSummary, importance),
        tags: Array.isArray(tags) ? tags.slice(0, 15).map(String) : [],
        occurred_at_ms: Date.now(),
        expires_at: expiresAt,
        is_deleted: false,
        updated_at: now,
      },
      $setOnInsert: {
        id: `mem_${crypto.randomUUID()}`,
        user_id: userId,
        relation_key: relKey,
        created_at: now,
      },
    },
    { upsert: true }
  );
  return memCol.findOne({ user_id: userId, relation_key: relKey });
}

export async function searchMemories(userId, { query = '', category = '', limit = 30 } = {}) {
  const memCol = await col('agent_memories');
  const now = new Date();
  const rows = await memCol
    .find({
      user_id: userId,
      is_deleted: { $ne: true },
      $or: [{ expires_at: null }, { expires_at: { $exists: false } }, { expires_at: { $gt: now } }],
      ...(category ? { category: String(category).toUpperCase() } : {}),
    })
    .sort({ importance: -1, occurred_at_ms: -1 })
    .limit(120)
    .toArray();
  const q = String(query || '').trim().toLowerCase();
  if (!q) return rows.slice(0, limit);
  const tokens = q.split(/\s+/).filter((t) => t.length >= 2);
  return rows
    .filter((r) => {
      const hay = `${r.encrypted_summary || ''} ${(r.tags || []).join(' ')} ${r.entity_id || ''}`.toLowerCase();
      return tokens.length === 0 ? hay.includes(q) : tokens.some((t) => hay.includes(t));
    })
    .slice(0, limit);
}

export async function deleteMemory(userId, memoryId) {
  const memCol = await col('agent_memories');
  await memCol.updateOne(
    { user_id: userId, id: String(memoryId) },
    { $set: { is_deleted: true, updated_at: new Date() } }
  );
}
