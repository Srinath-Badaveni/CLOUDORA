import crypto from 'crypto';
import { Router } from 'express';
import { col } from '../db/mongo.js';
import { requireAuth } from '../middleware/auth.js';
import { logAudit } from '../utils/audit.js';

const router = Router();

function sanitizeDeviceKeyPublic(doc) {
  return {
    deviceId: doc.device_id,
    deviceName: doc.device_name,
    deviceType: doc.device_type || 'web',
    boxPublicKey: doc.box_public_key,
    signPublicKey: doc.sign_public_key,
    fingerprint: doc.fingerprint,
    status: doc.status,
    keyVersion: Number(doc.key_version || 1),
    approvedBy: doc.approved_by || null,
    createdAt: doc.created_at,
    revokedAt: doc.revoked_at || null,
  };
}

router.get('/status', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const usersCol = await col('users');
    const keysCol = await col('device_keys');
    const recCol = await col('recovery_envelopes');

    const user = await usersCol.findOne({ id: userId });
    const devices = await keysCol.find({ user_id: userId }).sort({ created_at: -1 }).toArray();
    const rec = await recCol.findOne({ user_id: userId });

    const trustedCount = devices.filter((d) => d.status === 'trusted').length;
    const pendingCount = devices.filter((d) => d.status === 'pending_approval').length;

    return res.json({
      vaultInitialized: Boolean(user?.vault_key_version) || trustedCount > 0,
      currentKeyVersion: Number(user?.vault_key_version || 1),
      hasRecoveryEnvelope: Boolean(rec?.wrapped_vrk),
      trustedCount,
      pendingCount,
      devices: devices.map(sanitizeDeviceKeyPublic),
    });
  } catch (err) {
    console.error('[Keys] status error:', err);
    return res.status(500).json({ error: 'Failed to load key status' });
  }
});

router.post('/device/register', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const {
      deviceId,
      deviceName = 'Web Browser',
      deviceType = 'web',
      boxPublicKey,
      signPublicKey,
      fingerprint,
      initializeVault = false,
      recoveryEnvelope = null,
    } = req.body || {};

    if (!deviceId || !boxPublicKey || !signPublicKey || !fingerprint) {
      return res.status(400).json({ error: 'deviceId, boxPublicKey, signPublicKey, and fingerprint are required' });
    }
    // Never accept private keys on the backend
    if (req.body.boxSecretKey || req.body.signSecretKey || req.body.privateKey || req.body.vrk) {
      return res.status(400).json({ error: 'Private key material must never be sent to the server' });
    }

    const keysCol = await col('device_keys');
    const usersCol = await col('users');
    const existing = await keysCol.findOne({ device_id: String(deviceId) });
    if (existing) {
      if (existing.user_id !== userId) {
        return res.status(403).json({ error: 'Device key belongs to another account' });
      }
      if (existing.status === 'revoked') {
        return res.status(403).json({ error: 'Device key has been revoked' });
      }
      return res.json({ device: sanitizeDeviceKeyPublic(existing) });
    }

    const trustedDevices = await keysCol.find({ user_id: userId, status: 'trusted' }).toArray();
    const isFirstDevice = trustedDevices.length === 0;
    const status = isFirstDevice ? 'trusted' : 'pending_approval';
    const user = await usersCol.findOne({ id: userId });
    const currentKeyVersion = Number(user?.vault_key_version || 1);

    const doc = {
      device_id: String(deviceId).slice(0, 80),
      user_id: userId,
      device_name: String(deviceName).slice(0, 80),
      device_type: String(deviceType).slice(0, 32),
      box_public_key: String(boxPublicKey),
      sign_public_key: String(signPublicKey),
      fingerprint: String(fingerprint).slice(0, 64),
      status,
      key_version: isFirstDevice ? currentKeyVersion : 0,
      approved_by: isFirstDevice ? 'self_init' : null,
      created_at: new Date(),
      revoked_at: null,
    };

    await keysCol.insertOne(doc);

    if (isFirstDevice && (initializeVault || !user?.vault_key_version)) {
      await usersCol.updateOne({ id: userId }, { $set: { vault_key_version: currentKeyVersion } });
    }

    if (isFirstDevice && recoveryEnvelope?.wrappedVrk && recoveryEnvelope?.saltB64) {
      const recCol = await col('recovery_envelopes');
      await recCol.updateOne(
        { user_id: userId },
        {
          $set: {
            user_id: userId,
            salt_b64: String(recoveryEnvelope.saltB64),
            wrapped_vrk: String(recoveryEnvelope.wrappedVrk),
            key_version: currentKeyVersion,
            updated_at: new Date(),
          },
        },
        { upsert: true }
      );
    }

    await logAudit({
      userId,
      deviceId: doc.device_id,
      eventType: isFirstDevice ? 'VAULT_INITIALIZED' : 'DEVICE_KEY_REGISTERED_PENDING',
      ipAddress: req.ip,
      details: { fingerprint: doc.fingerprint, deviceType: doc.device_type },
    });

    return res.status(201).json({
      device: sanitizeDeviceKeyPublic(doc),
      currentKeyVersion,
      requiresApproval: status === 'pending_approval',
    });
  } catch (err) {
    console.error('[Keys] register error:', err);
    return res.status(500).json({ error: 'Failed to register device key' });
  }
});

router.post('/device/approve', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const { targetDeviceId, approverDeviceId, envelope } = req.body || {};
    if (!targetDeviceId || !approverDeviceId || !envelope?.ciphertext || !envelope?.nonce || !envelope?.signature) {
      return res.status(400).json({ error: 'targetDeviceId, approverDeviceId, and encrypted key envelope are required' });
    }

    const keysCol = await col('device_keys');
    const approver = await keysCol.findOne({ device_id: approverDeviceId, user_id: userId });
    if (!approver || approver.status !== 'trusted') {
      return res.status(403).json({ error: 'Approver device is not trusted' });
    }

    const target = await keysCol.findOne({ device_id: targetDeviceId, user_id: userId });
    if (!target) {
      return res.status(404).json({ error: 'Target device key not found' });
    }
    if (target.status === 'revoked') {
      return res.status(403).json({ error: 'Cannot approve a revoked device' });
    }

    const keyVersion = Number(envelope.keyVersion || 1);
    const envCol = await col('vault_envelopes');
    await envCol.updateOne(
      { target_device_id: targetDeviceId, key_version: keyVersion },
      {
        $set: {
          user_id: userId,
          target_device_id: targetDeviceId,
          sender_device_id: approverDeviceId,
          key_version: keyVersion,
          nonce: String(envelope.nonce),
          ciphertext: String(envelope.ciphertext),
          signature: String(envelope.signature),
          created_at: new Date(),
        },
      },
      { upsert: true }
    );

    await keysCol.updateOne(
      { device_id: targetDeviceId },
      { $set: { status: 'trusted', key_version: keyVersion, approved_by: approverDeviceId } }
    );

    await logAudit({
      userId,
      deviceId: targetDeviceId,
      eventType: 'DEVICE_KEY_APPROVED',
      ipAddress: req.ip,
      details: { approvedBy: approverDeviceId, keyVersion },
    });

    return res.json({ ok: true, targetDeviceId, status: 'trusted', keyVersion });
  } catch (err) {
    console.error('[Keys] approve error:', err);
    return res.status(500).json({ error: 'Failed to approve device' });
  }
});

router.get('/device/:deviceId/envelope', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const { deviceId } = req.params;
    const keysCol = await col('device_keys');
    const dev = await keysCol.findOne({ device_id: deviceId, user_id: userId });
    if (!dev) return res.status(404).json({ error: 'Device key not found' });
    if (dev.status !== 'trusted') {
      return res.status(403).json({ error: `Device is ${dev.status}; key envelope withheld` });
    }

    const envCol = await col('vault_envelopes');
    const envelopes = await envCol
      .find({ target_device_id: deviceId, user_id: userId })
      .sort({ key_version: -1 })
      .limit(1)
      .toArray();

    if (envelopes.length === 0) {
      return res.status(404).json({ error: 'No encrypted key envelope found for this device' });
    }

    const env = envelopes[0];
    const sender = await keysCol.findOne({ device_id: env.sender_device_id, user_id: userId });
    if (!sender) {
      return res.status(404).json({ error: 'Sender device key not found' });
    }

    return res.json({
      envelope: {
        targetDeviceId: env.target_device_id,
        senderDeviceId: env.sender_device_id,
        keyVersion: env.key_version,
        nonce: env.nonce,
        ciphertext: env.ciphertext,
        signature: env.signature,
      },
      senderBoxPublicKey: sender.box_public_key,
      senderSignPublicKey: sender.sign_public_key,
    });
  } catch (err) {
    console.error('[Keys] envelope error:', err);
    return res.status(500).json({ error: 'Failed to fetch key envelope' });
  }
});

router.post('/device/:deviceId/revoke', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const { deviceId } = req.params;
    const keysCol = await col('device_keys');
    const dev = await keysCol.findOne({ device_id: deviceId, user_id: userId });
    if (!dev) return res.status(404).json({ error: 'Device key not found' });

    await keysCol.updateOne(
      { device_id: deviceId, user_id: userId },
      { $set: { status: 'revoked', revoked_at: new Date() } }
    );
    const envCol = await col('vault_envelopes');
    await envCol.deleteMany({ target_device_id: deviceId, user_id: userId });

    await logAudit({
      userId,
      deviceId,
      eventType: 'DEVICE_KEY_REVOKED',
      ipAddress: req.ip,
      details: { fingerprint: dev.fingerprint },
    });

    return res.json({ ok: true, deviceId, status: 'revoked' });
  } catch (err) {
    console.error('[Keys] revoke error:', err);
    return res.status(500).json({ error: 'Failed to revoke device key' });
  }
});

router.post('/rotate', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const { senderDeviceId, newKeyVersion, envelopes = [], recoveryEnvelope = null } = req.body || {};
    if (!senderDeviceId || !newKeyVersion || !Array.isArray(envelopes) || envelopes.length === 0) {
      return res.status(400).json({ error: 'senderDeviceId, newKeyVersion, and envelopes are required' });
    }

    const keysCol = await col('device_keys');
    const sender = await keysCol.findOne({ device_id: senderDeviceId, user_id: userId });
    if (!sender || sender.status !== 'trusted') {
      return res.status(403).json({ error: 'Only a trusted device can rotate vault keys' });
    }

    const usersCol = await col('users');
    const envCol = await col('vault_envelopes');

    for (const env of envelopes) {
      const target = await keysCol.findOne({ device_id: env.targetDeviceId, user_id: userId });
      if (!target || target.status !== 'trusted') {
        return res.status(400).json({ error: `Target device ${env.targetDeviceId} is not trusted` });
      }
      await envCol.updateOne(
        { target_device_id: env.targetDeviceId, key_version: Number(newKeyVersion) },
        {
          $set: {
            user_id: userId,
            target_device_id: env.targetDeviceId,
            sender_device_id: senderDeviceId,
            key_version: Number(newKeyVersion),
            nonce: String(env.nonce),
            ciphertext: String(env.ciphertext),
            signature: String(env.signature),
            created_at: new Date(),
          },
        },
        { upsert: true }
      );
      await keysCol.updateOne({ device_id: env.targetDeviceId }, { $set: { key_version: Number(newKeyVersion) } });
    }

    await usersCol.updateOne({ id: userId }, { $set: { vault_key_version: Number(newKeyVersion) } });

    if (recoveryEnvelope?.wrappedVrk && recoveryEnvelope?.saltB64) {
      const recCol = await col('recovery_envelopes');
      await recCol.updateOne(
        { user_id: userId },
        {
          $set: {
            user_id: userId,
            salt_b64: String(recoveryEnvelope.saltB64),
            wrapped_vrk: String(recoveryEnvelope.wrappedVrk),
            key_version: Number(newKeyVersion),
            updated_at: new Date(),
          },
        },
        { upsert: true }
      );
    }

    await logAudit({
      userId,
      deviceId: senderDeviceId,
      eventType: 'VAULT_KEY_ROTATED',
      ipAddress: req.ip,
      details: { newKeyVersion: Number(newKeyVersion), recipients: envelopes.length },
    });

    return res.json({ ok: true, newKeyVersion: Number(newKeyVersion) });
  } catch (err) {
    console.error('[Keys] rotate error:', err);
    return res.status(500).json({ error: 'Failed to rotate vault key' });
  }
});

router.post('/recovery', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const { saltB64, wrappedVrk, keyVersion = 1 } = req.body || {};
    if (!saltB64 || !wrappedVrk) {
      return res.status(400).json({ error: 'saltB64 and wrappedVrk are required' });
    }
    const recCol = await col('recovery_envelopes');
    await recCol.updateOne(
      { user_id: userId },
      {
        $set: {
          user_id: userId,
          salt_b64: String(saltB64),
          wrapped_vrk: String(wrappedVrk),
          key_version: Number(keyVersion),
          updated_at: new Date(),
        },
      },
      { upsert: true }
    );
    await logAudit({ userId, eventType: 'RECOVERY_ENVELOPE_UPDATED', ipAddress: req.ip });
    return res.json({ ok: true });
  } catch {
    return res.status(500).json({ error: 'Failed to store recovery envelope' });
  }
});

router.get('/recovery', requireAuth, async (req, res) => {
  try {
    const recCol = await col('recovery_envelopes');
    const rec = await recCol.findOne({ user_id: req.session.userId });
    if (!rec) return res.status(404).json({ error: 'No recovery envelope configured' });
    return res.json({
      saltB64: rec.salt_b64,
      wrappedVrk: rec.wrapped_vrk,
      keyVersion: Number(rec.key_version || 1),
    });
  } catch {
    return res.status(500).json({ error: 'Failed to fetch recovery envelope' });
  }
});

router.post('/pairing/qr-challenge', requireAuth, async (req, res) => {
  const challengeId = crypto.randomBytes(16).toString('hex');
  return res.json({
    challengeId,
    expiresAt: new Date(Date.now() + 5 * 60 * 1000).toISOString(),
  });
});

export default router;
