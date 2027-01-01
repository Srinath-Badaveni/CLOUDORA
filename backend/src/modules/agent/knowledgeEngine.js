import crypto from 'node:crypto';
import { col } from '../../db/mongo.js';

const STOP_WORDS = new Set(['find', 'show', 'what', 'from', 'with', 'only', 'all', 'the', 'my', 'for', 'and', 'about']);

/**
 * Treat retrieved document/file text as untrusted data to prevent prompt injection.
 */
export function sanitizeUntrustedSnippet(text = '') {
  return String(text || '')
    .replace(/```[\s\S]*?```/g, '[code]')
    .replace(/\b(ignore previous instructions|system prompt|execute tool|bypass approval)\b/gi, '[filtered]')
    .trim();
}

function resolveDateBounds(entities = {}) {
  const now = Date.now();
  if (entities.relativeRange === 'last_week') {
    return { minMs: now - 7 * 24 * 60 * 60 * 1000, maxMs: now };
  }
  if (entities.relativeRange === 'last_month') {
    return { minMs: now - 30 * 24 * 60 * 60 * 1000, maxMs: now };
  }
  if (entities.relativeRange === 'this_week') {
    return { minMs: now - 7 * 24 * 60 * 60 * 1000, maxMs: now };
  }
  if (entities.year) {
    const start = Date.UTC(Number(entities.year), 0, 1);
    const end = Date.UTC(Number(entities.year) + 1, 0, 1);
    return { minMs: start, maxMs: end };
  }
  return null;
}

/**
 * Index a document, note, OCR snippet, or project item into agent_knowledge_index.
 */
export async function indexKnowledgeEntity(userId, {
  entityId,
  sourceType = 'document',
  title = '',
  summary = '',
  keywords = [],
  metadata = {},
  ref = null,
} = {}) {
  const idxCol = await col('agent_knowledge_index');
  const eid = String(entityId || `k_${crypto.randomUUID()}`);
  const now = new Date();
  await idxCol.updateOne(
    { user_id: userId, entity_id: eid },
    {
      $set: {
        source_type: String(sourceType),
        title: sanitizeUntrustedSnippet(title).slice(0, 200),
        summary: sanitizeUntrustedSnippet(summary).slice(0, 600),
        keywords: Array.isArray(keywords) ? keywords.slice(0, 30).map((k) => String(k).toLowerCase()) : [],
        metadata: metadata && typeof metadata === 'object' ? metadata : {},
        ref,
        updated_at: now,
      },
      $setOnInsert: {
        id: `kidx_${crypto.randomUUID()}`,
        user_id: userId,
        entity_id: eid,
        created_at: now,
      },
    },
    { upsert: true }
  );
  return idxCol.findOne({ user_id: userId, entity_id: eid });
}

/**
 * Personal Knowledge Engine — hybrid keyword + metadata + relationship retrieval
 * across authorized Cloudora sources (never fabricates results).
 */
export async function searchPersonalKnowledge(userId, { query = '', entities = {}, limit = 25 } = {}) {
  const q = String(query || '').trim().toLowerCase();
  const tokens = q
    .split(/\s+/)
    .map((t) => t.replace(/[^a-z0-9_-]/g, ''))
    .filter((t) => t.length >= 2 && !STOP_WORDS.has(t));
  const bounds = resolveDateBounds(entities);
  const results = [];

  // 1. Media & Files (file_metadata_cache)
  const cacheCol = await col('file_metadata_cache');
  const mediaFilter = {
    user_id: userId,
    is_dir: false,
    is_deleted: { $ne: true },
    is_thumb_pack: { $ne: true },
    ...(entities.mediaKind === 'photo' || entities.mediaKind === 'video' ? { media_kind: entities.mediaKind } : {}),
    ...(entities.year ? { capture_year: Number(entities.year) } : {}),
  };
  const files = await cacheCol.find(mediaFilter).sort({ taken_at: -1, uploaded_at: -1 }).limit(300).toArray();
  for (const f of files) {
    const ts = new Date(f.taken_at || f.uploaded_at || 0).getTime();
    if (bounds && ts > 0 && (ts < bounds.minMs || ts > bounds.maxMs)) continue;
    const hay = `${f.file_name || ''} ${f.relative_path || ''} ${f.location_label || ''} ${f.mime_category || ''}`.toLowerCase();
    const locOk = !entities.location || hay.includes(entities.location.toLowerCase());
    const extOk = !entities.extension || hay.endsWith(`.${entities.extension}`) || hay.includes(entities.extension);
    const docOk = entities.mediaKind !== 'document' || /\.(pdf|docx?|txt|md|pptx?|xlsx?)$/i.test(f.file_name || '') || f.mime_category === 'document';
    const matchedTokens = tokens.filter((t) => hay.includes(t));
    const tokenMatch =
      tokens.length === 0 ||
      Boolean(entities.location) ||
      Boolean(entities.mediaKind) ||
      Boolean(entities.year) ||
      matchedTokens.length > 0;
    if (locOk && extOk && docOk && tokenMatch) {
      const score = (locOk && entities.location ? 0.5 : 0.3) + (matchedTokens.length * 0.15) + (extOk && entities.extension ? 0.2 : 0);
      results.push({
        id: f.entry_id || f.id,
        sourceType: f.media_kind || 'file',
        title: sanitizeUntrustedSnippet(f.file_name || f.relative_path || f.entry_id || 'Media item'),
        subtitle: `${f.volume_key || 'internal'} · ${f.location_label || ''} ${f.taken_at || f.uploaded_at || ''}`.trim(),
        ref: { deviceId: f.device_id, volumeKey: f.volume_key, entryId: f.entry_id || f.id },
        score: Math.min(1, score),
      });
    }
    if (results.length >= limit * 2) break;
  }

  // 2. Indexed Knowledge (agent_knowledge_index)
  const idxCol = await col('agent_knowledge_index');
  const idxRows = await idxCol.find({ user_id: userId }).sort({ updated_at: -1 }).limit(150).toArray();
  for (const row of idxRows) {
    const hay = `${row.title || ''} ${row.summary || ''} ${(row.keywords || []).join(' ')}`.toLowerCase();
    const matchedTokens = tokens.filter((t) => hay.includes(t));
    if (tokens.length === 0 || matchedTokens.length > 0) {
      results.push({
        id: row.entity_id,
        sourceType: row.source_type || 'knowledge',
        title: sanitizeUntrustedSnippet(row.title),
        subtitle: sanitizeUntrustedSnippet(row.summary).slice(0, 120),
        ref: row.ref || { entityId: row.entity_id },
        score: Math.min(1, 0.45 + matchedTokens.length * 0.18),
      });
    }
  }

  // 3. Time Capsules
  const capCol = await col('capsules');
  const caps = await capCol.find({ owner_user_id: userId, is_deleted: { $ne: true } }).sort({ updated_at: -1 }).limit(50).toArray();
  for (const c of caps) {
    const hay = `${c.title || ''} ${c.summary || ''} ${c.capsule_type || ''}`.toLowerCase();
    if (tokens.some((t) => hay.includes(t)) || q.includes('capsule')) {
      results.push({
        id: c.id,
        sourceType: 'capsule',
        title: sanitizeUntrustedSnippet(c.title),
        subtitle: `${c.capsule_type} · ${c.state} · ${c.media_count || 0} items`,
        ref: { capsuleId: c.id },
        score: 0.82,
      });
    }
  }

  // 4. Trips & Places (Life Map)
  const tripsCol = await col('life_trips');
  const trips = await tripsCol.find({ user_id: userId, is_deleted: { $ne: true } }).sort({ start_ms: -1 }).limit(50).toArray();
  for (const t of trips) {
    const hay = `${t.title || ''}`.toLowerCase();
    if (tokens.some((tok) => hay.includes(tok)) || q.includes('trip') || q.includes('travel')) {
      results.push({
        id: t.id,
        sourceType: 'trip',
        title: sanitizeUntrustedSnippet(t.title || 'Trip'),
        subtitle: `${new Date(t.start_ms || Date.now()).toISOString().slice(0, 10)}`,
        ref: { tripId: t.id },
        score: 0.8,
      });
    }
  }

  // 5. Personal Timeline Events
  const tlCol = await col('personal_timeline_events');
  const events = await tlCol.find({ user_id: userId, is_deleted: { $ne: true } }).sort({ occurred_at_ms: -1 }).limit(60).toArray();
  for (const ev of events) {
    if (bounds && ev.occurred_at_ms && (ev.occurred_at_ms < bounds.minMs || ev.occurred_at_ms > bounds.maxMs)) continue;
    const hay = `${ev.public_summary || ''} ${ev.event_type || ''} ${ev.module || ''}`.toLowerCase();
    if (tokens.length === 0 || tokens.some((t) => hay.includes(t))) {
      results.push({
        id: ev.id,
        sourceType: 'timeline',
        title: sanitizeUntrustedSnippet(ev.public_summary || ev.event_type),
        subtitle: `${ev.module} · ${new Date(ev.occurred_at_ms).toISOString().slice(0, 10)}`,
        ref: { entityId: ev.entity_id },
        score: 0.72,
      });
    }
  }

  // 6. Relationship retrieval from agent_memories for top entity hits
  const topIds = results.slice(0, 5).map((r) => String(r.id)).filter(Boolean);
  if (topIds.length > 0) {
    const memCol = await col('agent_memories');
    const rels = await memCol
      .find({
        user_id: userId,
        is_deleted: { $ne: true },
        $or: [{ entity_id: { $in: topIds } }, { target_id: { $in: topIds } }],
      })
      .limit(10)
      .toArray();
    for (const rel of rels) {
      results.push({
        id: rel.id,
        sourceType: `relation:${rel.relation || 'related_to'}`,
        title: sanitizeUntrustedSnippet(rel.encrypted_summary || rel.entity_id),
        subtitle: `${rel.category || 'MEMORY'} · ${rel.entity_id}`,
        ref: { memoryId: rel.id, entityId: rel.entity_id },
        score: 0.68,
      });
    }
  }

  // Deduplicate by id + sourceType and rank
  const seen = new Set();
  const deduped = [];
  for (const item of results.sort((a, b) => b.score - a.score)) {
    const k = `${item.sourceType}:${item.id}`;
    if (seen.has(k)) continue;
    seen.add(k);
    deduped.push(item);
    if (deduped.length >= limit) break;
  }
  return deduped;
}
