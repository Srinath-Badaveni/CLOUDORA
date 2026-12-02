import crypto from 'crypto';
import { col } from '../db/mongo.js';

export async function logAudit({ userId = null, deviceId = null, eventType, ipAddress = null, details = null }) {
  try {
    const auditLogs = await col('audit_logs');
    await auditLogs.insertOne({
      id: crypto.randomUUID(),
      user_id: userId,
      device_id: deviceId,
      event_type: eventType,
      ip_address: ipAddress,
      details,
      created_at: new Date(),
    });
  } catch (err) {
    console.error('[Audit] Failed to write audit log:', err.message);
  }
}
