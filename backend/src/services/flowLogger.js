import crypto from 'crypto';
import { col } from '../db/mongo.js';

const MAX_FLOW_LOGS_PER_USER = 250;

/**
 * Records a two-way data flow event (Upload / Staging / Agent Retrieval / Delivery / Direct Relay)
 * so the user can inspect exactly which Cloud service & account handled each transfer.
 */
export async function recordFlowLog({
  userId,
  direction = 'agent_to_cloud', // 'client_to_cloud' | 'cloud_to_agent' | 'agent_to_cloud' | 'cloud_to_client' | 'agent_to_client_ws'
  stage = 'retrieval',
  provider = 'gdrive',
  accountLabel = '',
  role = 'agent_retrieve',
  deviceId = '',
  fileId = '',
  fileName = '',
  sizeBytes = 0,
  durationMs = 0,
  status = 'ok',
  detail = '',
}) {
  if (!userId) return null;
  try {
    const logsCol = await col('flow_logs');
    const doc = {
      id: crypto.randomUUID(),
      user_id: String(userId),
      direction: String(direction),
      stage: String(stage),
      provider: String(provider || ''),
      account_label: String(accountLabel || ''),
      role: String(role || ''),
      device_id: String(deviceId || ''),
      file_id: String(fileId || ''),
      file_name: String(fileName || ''),
      size_bytes: Math.max(0, Number(sizeBytes) || 0),
      duration_ms: Math.max(0, Number(durationMs) || 0),
      status: String(status || 'ok'),
      detail: String(detail || '').slice(0, 300),
      created_at: new Date(),
    };
    await logsCol.insertOne(doc);

    // Best-effort cap per user so flow_logs remains compact
    const count = await logsCol.countDocuments({ user_id: String(userId) }).catch(() => 0);
    if (count > MAX_FLOW_LOGS_PER_USER + 25) {
      const oldest = await logsCol
        .find({ user_id: String(userId) })
        .sort({ created_at: -1 })
        .skip(MAX_FLOW_LOGS_PER_USER)
        .limit(100)
        .toArray();
      if (oldest.length > 0) {
        await logsCol.deleteMany({ id: { $in: oldest.map((o) => o.id) } }).catch(() => {});
      }
    }
    return doc;
  } catch {
    return null;
  }
}

export async function listFlowLogs(userId, limit = 100) {
  if (!userId) return [];
  const logsCol = await col('flow_logs');
  const safeLimit = Math.min(250, Math.max(1, Number(limit) || 100));
  return await logsCol
    .find({ user_id: String(userId) })
    .sort({ created_at: -1 })
    .limit(safeLimit)
    .toArray();
}

export async function clearFlowLogs(userId) {
  if (!userId) return 0;
  const logsCol = await col('flow_logs');
  const res = await logsCol.deleteMany({ user_id: String(userId) });
  return Number(res?.deletedCount || 0);
}
