import crypto from 'node:crypto';
import { col } from '../../db/mongo.js';

export const TOOL_NAMESPACES = [
  'media',
  'capsule',
  'lifemap',
  'timeline',
  'documents',
  'devices',
  'storage',
  'automation',
  'productivity',
  'research',
  'developer',
];

const DESTRUCTIVE_DEFAULT_NAMESPACES = new Set(['capsule', 'devices', 'storage', 'automation']);

export async function getToolPermissionsForUser(userId) {
  const permCol = await col('agent_tool_permissions');
  const rows = await permCol.find({ user_id: userId }).toArray();
  const byNs = new Map(rows.map((r) => [r.namespace, r]));
  return TOOL_NAMESPACES.map((ns) => {
    const existing = byNs.get(ns);
    if (existing) return existing;
    return {
      id: `perm_default_${ns}`,
      user_id: userId,
      namespace: ns,
      allowed: true,
      require_approval: DESTRUCTIVE_DEFAULT_NAMESPACES.has(ns),
    };
  });
}

export async function setToolPermission(userId, namespaceOrId, { allowed = true, requireApproval = true } = {}) {
  const permCol = await col('agent_tool_permissions');
  let namespace = namespaceOrId;
  if (!TOOL_NAMESPACES.includes(namespace)) {
    const byId = await permCol.findOne({ user_id: userId, id: String(namespaceOrId) });
    if (byId && TOOL_NAMESPACES.includes(byId.namespace)) {
      namespace = byId.namespace;
    } else if (String(namespaceOrId).startsWith('perm_default_')) {
      namespace = String(namespaceOrId).replace('perm_default_', '');
    }
  }
  if (!TOOL_NAMESPACES.includes(namespace)) {
    throw Object.assign(new Error(`Unknown tool namespace: ${namespaceOrId}`), { status: 400 });
  }
  const now = new Date();
  await permCol.updateOne(
    { user_id: userId, namespace },
    {
      $set: {
        allowed: Boolean(allowed),
        require_approval: Boolean(requireApproval),
        updated_at: now,
      },
      $setOnInsert: {
        id: `perm_${crypto.randomUUID()}`,
        user_id: userId,
        namespace,
        created_at: now,
      },
    },
    { upsert: true }
  );
  return permCol.findOne({ user_id: userId, namespace });
}

/**
 * Independent server-side authorization boundary — model output can NEVER bypass this check.
 */
export async function authorizeToolExecution(userId, namespace, { isDestructive = false } = {}) {
  if (!TOOL_NAMESPACES.includes(namespace)) {
    return { allowed: false, requiresApproval: true, reason: 'Unknown tool namespace' };
  }
  const permCol = await col('agent_tool_permissions');
  const row = await permCol.findOne({ user_id: userId, namespace });
  const allowed = row ? Boolean(row.allowed) : true;
  if (!allowed) {
    return { allowed: false, requiresApproval: true, reason: `Tool namespace '${namespace}' is disabled by user` };
  }
  const requiresApproval = isDestructive || (row ? Boolean(row.require_approval) : DESTRUCTIVE_DEFAULT_NAMESPACES.has(namespace));
  return { allowed: true, requiresApproval };
}
