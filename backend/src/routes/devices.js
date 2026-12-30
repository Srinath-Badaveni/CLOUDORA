import crypto from 'crypto';
import argon2 from 'argon2';
import { Router } from 'express';
import { col } from '../db/mongo.js';
import { config } from '../config.js';
import { requireAuth, requireAuthOrAgentDevice } from '../middleware/auth.js';
import { pairingLimiter } from '../middleware/rateLimit.js';
import { logAudit } from '../utils/audit.js';
import { disconnectDevice, isDeviceConnected, notifyDeviceDropSync, requestDeviceStorageStatus } from '../ws/agentHub.js';

const router = Router();

function generatePairingCode() {
  const part1 = crypto.randomBytes(2).toString('hex').toUpperCase();
  const part2 = crypto.randomBytes(2).toString('hex').toUpperCase();
  return `PC-${part1}-${part2}`;
}

router.get('/', requireAuth, async (req, res) => {
  try {
    const devicesCol = await col('devices');
    const volumesCol = await col('storage_volumes');

    const deviceDocs = await devicesCol
      .find({ user_id: req.session.userId })
      .sort({ created_at: -1 })
      .toArray();

    const volumesByDevice = new Map();
    for (const d of deviceDocs) {
      const vols = await volumesCol.find({ device_id: d.id }).sort({ volume_key: 1 }).toArray();
      volumesByDevice.set(
        d.id,
        vols.map((row) => ({
          volumeKey: row.volume_key,
          label: row.label,
          mountPath: row.mount_path,
          status: row.status,
          writable: Boolean(row.writable),
          readable: Boolean(row.readable),
          totalBytes: Number(row.total_bytes || 0),
          usedBytes: Number(row.used_bytes || 0),
          availableBytes: Number(row.available_bytes || 0),
          adapterType: row.adapter_type,
          details: row.details || null,
          updatedAt: row.updated_at,
        }))
      );
    }

    const devices = deviceDocs.map((d) => ({
      id: d.id,
      deviceName: d.device_name,
      status: d.status === 'revoked' ? 'revoked' : isDeviceConnected(d.id) ? 'online' : 'offline',
      agentVersion: d.agent_version || null,
      lastSeenAt: d.last_seen_at || null,
      lastSyncAt: d.last_sync_at || null,
      createdAt: d.created_at,
      revokedAt: d.revoked_at || null,
      volumes: volumesByDevice.get(d.id) || [],
    }));

    return res.json({ devices });
  } catch (err) {
    console.error('[Devices] list error:', err);
    return res.status(500).json({ error: 'Failed to load devices' });
  }
});

router.post('/pair', requireAuth, pairingLimiter, async (req, res) => {
  try {
    const { deviceName } = req.body || {};
    const safeName =
      typeof deviceName === 'string' && deviceName.trim()
        ? deviceName.trim().slice(0, 80)
        : 'Redmi 9 Power';

    const code = generatePairingCode();
    const expiresAt = new Date(Date.now() + config.pairingCodeTtlMs);

    const pairingCodes = await col('pairing_codes');
    await pairingCodes.insertOne({
      code,
      user_id: req.session.userId,
      device_name: safeName,
      expires_at: expiresAt,
      used_at: null,
      created_at: new Date(),
    });

    await logAudit({
      userId: req.session.userId,
      eventType: 'PAIRING_CODE_CREATED',
      ipAddress: req.ip,
      details: { deviceName: safeName, expiresAt: expiresAt.toISOString() },
    });

    return res.status(201).json({
      code,
      deviceName: safeName,
      expiresAt: expiresAt.toISOString(),
    });
  } catch (err) {
    console.error('[Devices] pair error:', err);
    return res.status(500).json({ error: 'Failed to create pairing code' });
  }
});

// Unified account login auto-pairing for android-agent (requires authenticated user session)
router.post('/auto-pair', requireAuth, async (req, res) => {
  try {
    const { deviceName } = req.body || {};
    const safeName =
      typeof deviceName === 'string' && deviceName.trim()
        ? deviceName.trim().slice(0, 80)
        : 'Redmi Storage Agent';

    const deviceId = `redmi-${crypto.randomBytes(4).toString('hex')}`;
    const deviceToken = crypto.randomBytes(32).toString('hex');
    const tokenHash = await argon2.hash(deviceToken, {
      type: argon2.argon2id,
      memoryCost: 19456,
      timeCost: 2,
      parallelism: 1,
    });

    const devicesCol = await col('devices');
    await devicesCol.insertOne({
      id: deviceId,
      user_id: req.session.userId,
      device_name: safeName,
      token_hash: tokenHash,
      status: 'offline',
      agent_version: null,
      last_seen_at: null,
      last_sync_at: null,
      created_at: new Date(),
      revoked_at: null,
    });

    await logAudit({
      userId: req.session.userId,
      deviceId,
      eventType: 'DEVICE_AUTO_PAIRED',
      ipAddress: req.ip,
      details: { deviceName: safeName },
    });

    return res.status(201).json({
      deviceId,
      deviceToken,
      deviceName: safeName,
    });
  } catch (err) {
    console.error('[Devices] auto-pair error:', err);
    return res.status(500).json({ error: 'Failed to link device' });
  }
});

router.post('/complete-pairing', pairingLimiter, async (req, res) => {
  try {
    const { code, deviceName } = req.body || {};
    if (!code || typeof code !== 'string') {
      return res.status(400).json({ error: 'Pairing code is required' });
    }

    const normalizedCode = code.trim().toUpperCase();
    const pairingCodes = await col('pairing_codes');
    const pairing = await pairingCodes.findOne({ code: normalizedCode });

    if (!pairing) {
      return res.status(404).json({ error: 'Invalid pairing code' });
    }
    if (pairing.used_at) {
      return res.status(409).json({ error: 'Pairing code has already been used' });
    }
    if (new Date(pairing.expires_at).getTime() < Date.now()) {
      return res.status(410).json({ error: 'Pairing code has expired' });
    }

    const deviceId = `redmi-${crypto.randomBytes(4).toString('hex')}`;
    const deviceToken = crypto.randomBytes(32).toString('hex');
    const tokenHash = await argon2.hash(deviceToken, {
      type: argon2.argon2id,
      memoryCost: 19456,
      timeCost: 2,
      parallelism: 1,
    });

    const finalName = pairing.device_name;

    await pairingCodes.updateOne({ code: normalizedCode }, { $set: { used_at: new Date() } });

    const devicesCol = await col('devices');
    await devicesCol.insertOne({
      id: deviceId,
      user_id: pairing.user_id,
      device_name: finalName,
      token_hash: tokenHash,
      status: 'offline',
      agent_version: null,
      last_seen_at: null,
      last_sync_at: null,
      created_at: new Date(),
      revoked_at: null,
    });

    await logAudit({
      userId: pairing.user_id,
      deviceId,
      eventType: 'DEVICE_PAIRED',
      ipAddress: req.ip,
      details: { deviceName: finalName },
    });

    return res.status(201).json({
      deviceId,
      deviceToken,
      deviceName: finalName,
    });
  } catch (err) {
    console.error('[Devices] complete-pairing error:', err);
    return res.status(500).json({ error: 'Failed to complete pairing' });
  }
});

router.post('/drop-dispatch', requireAuth, async (req, res) => {
  try {
    const receiverDeviceId = String(req.body?.receiverDeviceId || '').trim();
    const accountId = String(req.body?.accountId || '').trim();
    const transferId = String(req.body?.transferId || '').trim();
    const manifest = req.body?.manifest || null;
    if (!receiverDeviceId || !transferId || !manifest) {
      return res.status(400).json({ error: 'receiverDeviceId, transferId, and manifest are required' });
    }
    const queueCol = await col('drop_queue');
    const now = new Date();
    await queueCol.updateOne(
      { transfer_id: transferId, user_id: req.session.userId },
      {
        $set: {
          transfer_id: transferId,
          user_id: req.session.userId,
          receiver_device_id: receiverDeviceId,
          account_id: accountId,
          manifest,
          status: 'READY',
          updated_at: now,
        },
        $setOnInsert: { created_at: now },
      },
      { upsert: true }
    );
    const woken = notifyDeviceDropSync(receiverDeviceId, accountId, transferId, manifest);
    return res.json({ ok: true, notified: woken ? 1 : 0 });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to dispatch drop transfer' });
  }
});

router.get('/drop-pending', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const deviceId = String(req.headers['x-device-id'] || req.query.deviceId || '').trim();
    if (!deviceId) return res.status(400).json({ error: 'deviceId is required' });
    const queueCol = await col('drop_queue');
    const items = await queueCol
      .find({ user_id: req.authUserId, receiver_device_id: deviceId, status: 'READY' })
      .sort({ created_at: 1 })
      .limit(50)
      .toArray();
    return res.json({
      ok: true,
      items: items.map((x) => ({
        transferId: x.transfer_id,
        accountId: x.account_id || '',
        manifest: x.manifest,
      })),
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load pending drop transfers' });
  }
});

router.post('/drop-check-duplicates', requireAuth, async (req, res) => {
  try {
    const receiverDeviceId = String(req.body?.receiverDeviceId || '').trim();
    const hashes = Array.isArray(req.body?.hashes)
      ? req.body.hashes.map((h) => String(h || '').trim().toLowerCase()).filter(Boolean).slice(0, 500)
      : [];
    if (!receiverDeviceId || hashes.length === 0) {
      return res.json({ ok: true, existingHashes: [] });
    }
    const delCol = await col('drop_delivered');
    const found = await delCol
      .find({ user_id: req.session.userId, device_id: receiverDeviceId, sha256: { $in: hashes } })
      .project({ sha256: 1, _id: 0 })
      .toArray();
    return res.json({ ok: true, existingHashes: found.map((x) => x.sha256) });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to check duplicates' });
  }
});

router.post('/drop-ack', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const deviceId = String(req.headers['x-device-id'] || req.body?.deviceId || '').trim();
    const transferId = String(req.body?.transferId || '').trim();
    const status = String(req.body?.status || 'RECEIVED').trim();
    const error = String(req.body?.error || '').trim();
    const deliveredFiles = Array.isArray(req.body?.deliveredFiles) ? req.body.deliveredFiles : [];
    if (!transferId) return res.status(400).json({ error: 'transferId is required' });
    const queueCol = await col('drop_queue');
    await queueCol.updateOne(
      { transfer_id: transferId, user_id: req.authUserId },
      { $set: { status, error, updated_at: new Date() } }
    );
    if (status === 'RECEIVED' && deviceId && deliveredFiles.length > 0) {
      const delCol = await col('drop_delivered');
      const now = new Date();
      for (const f of deliveredFiles) {
        const sha = String(f?.sha256 || '').trim().toLowerCase();
        if (!sha) continue;
        await delCol.updateOne(
          { user_id: req.authUserId, device_id: deviceId, sha256: sha },
          {
            $set: {
              user_id: req.authUserId,
              device_id: deviceId,
              sha256: sha,
              file_name: String(f?.fileName || ''),
              plain_size: Number(f?.plainSize || 0),
              delivered_at: now,
            },
          },
          { upsert: true }
        );
      }
    }
    return res.json({ ok: true });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to acknowledge drop transfer' });
  }
});

router.post('/drop-notify', requireAuth, async (req, res) => {
  try {
    const accountId = String(req.body?.accountId || '').trim();
    const devicesCol = await col('devices');
    const list = await devicesCol.find({ user_id: req.session.userId, status: 'approved' }).toArray();
    let notified = 0;
    for (const d of list) {
      if (notifyDeviceDropSync(d.id, accountId)) notified += 1;
    }
    return res.json({ ok: true, notified });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to notify agent drop sync' });
  }
});

router.post('/:id/refresh-storage', requireAuth, async (req, res) => {
  try {
    const { id } = req.params;
    const devicesCol = await col('devices');
    const own = await devicesCol.findOne({ id, user_id: req.session.userId });
    if (!own) {
      return res.status(404).json({ error: 'Device not found' });
    }
    const sent = requestDeviceStorageStatus(id);
    if (!sent) {
      return res.status(409).json({ error: 'Device is offline' });
    }
    return res.json({ requested: true });
  } catch (err) {
    console.error('[Devices] refresh-storage error:', err);
    return res.status(500).json({ error: 'Failed to request storage refresh' });
  }
});

router.post('/:id/approve', requireAuth, async (req, res) => {
  try {
    const { id } = req.params;
    const devicesCol = await col('devices');
    const result = await devicesCol.updateOne(
      { id, user_id: req.session.userId },
      { $set: { status: 'offline', revoked_at: null } }
    );
    if (result.matchedCount === 0) {
      return res.status(404).json({ error: 'Device not found' });
    }

    await logAudit({
      userId: req.session.userId,
      deviceId: id,
      eventType: 'DEVICE_APPROVED',
      ipAddress: req.ip,
    });

    return res.json({ ok: true, id, status: 'offline' });
  } catch (err) {
    console.error('[Devices] approve error:', err);
    return res.status(500).json({ error: 'Failed to approve device' });
  }
});

router.post('/:id/revoke', requireAuth, async (req, res) => {
  try {
    const { id } = req.params;
    const devicesCol = await col('devices');
    const result = await devicesCol.updateOne(
      { id, user_id: req.session.userId },
      { $set: { status: 'revoked', revoked_at: new Date() } }
    );
    if (result.matchedCount === 0) {
      return res.status(404).json({ error: 'Device not found' });
    }

    disconnectDevice(id, 'Device revoked by owner');

    await logAudit({
      userId: req.session.userId,
      deviceId: id,
      eventType: 'DEVICE_REVOKED',
      ipAddress: req.ip,
    });

    return res.json({ ok: true, id, status: 'revoked' });
  } catch (err) {
    console.error('[Devices] revoke error:', err);
    return res.status(500).json({ error: 'Failed to revoke device' });
  }
});

router.delete('/:id', requireAuth, async (req, res) => {
  try {
    const { id } = req.params;
    const devicesCol = await col('devices');
    const result = await devicesCol.deleteOne({ id, user_id: req.session.userId });
    if (result.deletedCount === 0) {
      return res.status(404).json({ error: 'Device not found' });
    }

    const volumesCol = await col('storage_volumes');
    const cacheCol = await col('file_metadata_cache');
    await volumesCol.deleteMany({ device_id: id });
    await cacheCol.deleteMany({ device_id: id });

    disconnectDevice(id, 'Device deleted by owner');
    await logAudit({
      userId: req.session.userId,
      deviceId: id,
      eventType: 'DEVICE_DELETED',
      ipAddress: req.ip,
    });
    return res.json({ ok: true });
  } catch (err) {
    console.error('[Devices] delete error:', err);
    return res.status(500).json({ error: 'Failed to delete device' });
  }
});

export default router;
