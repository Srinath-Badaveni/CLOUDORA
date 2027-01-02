import crypto from 'crypto';
import { Router } from 'express';
import rateLimit from 'express-rate-limit';
import argon2 from 'argon2';
import { col } from '../db/mongo.js';
import { requireAuth } from '../middleware/auth.js';
import { logAudit } from '../utils/audit.js';
import { notifyUserPlaintextMode } from '../ws/agentHub.js';

const router = Router();

const keyOpsLimiter = rateLimit({
  windowMs: 60 * 1000,
  max: 60,
  standardHeaders: true,
  legacyHeaders: false,
  message: { error: 'Too many encryption control requests, slow down.' },
});

const FORBIDDEN_SECRET_FIELDS = new Set([
  'ark',
  'plaintextArk',
  'rawArk',
  'vaultKey',
  'rawVaultKey',
  'plaintextVaultKey',
  'fek',
  'rawFek',
  'plaintextFek',
  'recoverySecret',
  'rawRecoverySecret',
  'privateKey',
  'masterRsaPrivateKey',
  'rawMasterRsaPrivateKey',
  'masterPassword',
  'boxSecretKey',
  'signSecretKey',
  'vrk',
  'rawVrk',
  'password',
  'recoveryPassword',
]);

function hasForbiddenSecretField(val, depth = 0) {
  if (!val || typeof val !== 'object' || depth > 5) return null;
  if (Array.isArray(val)) {
    for (const item of val) {
      const hit = hasForbiddenSecretField(item, depth + 1);
      if (hit) return hit;
    }
    return null;
  }
  for (const [k, v] of Object.entries(val)) {
    if (FORBIDDEN_SECRET_FIELDS.has(k) && v !== undefined && v !== null && v !== '') {
      return k;
    }
    const hit = hasForbiddenSecretField(v, depth + 1);
    if (hit) return hit;
  }
  return null;
}

function rejectPlaintextSecrets(req, res, next) {
  const hit = hasForbiddenSecretField(req.body);
  if (hit) {
    return res.status(400).json({
      error: `Plaintext key or secret field "${hit}" must never be transmitted to the backend`,
      code: 'PLAINTEXT_KEY_FORBIDDEN',
    });
  }
  return next();
}

async function recordSecurityEvent({ userId, deviceId = null, eventType, details = {}, ipAddress = null }) {
  const safeDetails = {};
  for (const [k, v] of Object.entries(details || {})) {
    if (!FORBIDDEN_SECRET_FIELDS.has(k)) safeDetails[k] = v;
  }
  const secCol = await col('security_events');
  const eventDoc = {
    id: crypto.randomUUID(),
    user_id: String(userId),
    device_id: deviceId ? String(deviceId) : null,
    event_type: String(eventType),
    details: safeDetails,
    ip_address: ipAddress || null,
    created_at: new Date(),
  };
  await secCol.insertOne(eventDoc);
  await logAudit({ userId, deviceId, eventType, ipAddress, details: safeDetails });
  return eventDoc;
}

router.use(requireAuth, keyOpsLimiter, rejectPlaintextSecrets);

/**
 * Initialize hierarchical ARK + 4 category Vault Keys + initial recovery backups & enrolled device.
 */
router.post('/initialize', async (req, res) => {
  try {
    const userId = req.session.userId;
    const {
      arkVersion = 1,
      vaults = [],
      recoveryBackups = [],
      device = null,
      masterLock = null,
    } = req.body || {};

    if (!Array.isArray(vaults) || vaults.length < 4) {
      return res.status(400).json({ error: 'All four category vaults (photos, videos, documents, other) are required' });
    }
    const seenTypes = new Set();
    for (const v of vaults) {
      if (!v?.vaultId || !v?.vaultType || !v?.wrappedVaultKey || !v?.wrappingNonce) {
        return res.status(400).json({ error: 'Each vault requires vaultId, vaultType, wrappedVaultKey, and wrappingNonce' });
      }
      seenTypes.add(v.vaultType);
    }
    for (const reqType of ['photos', 'videos', 'documents', 'other']) {
      if (!seenTypes.has(reqType)) {
        return res.status(400).json({ error: `Missing required category vault: ${reqType}` });
      }
    }

    const now = new Date();
    const accCol = await col('account_key_metadata');
    const existingAcc = await accCol.findOne({ user_id: userId });
    if (existingAcc && Number(existingAcc.ark_version || 1) >= Number(arkVersion)) {
      return res.status(409).json({ error: 'Account encryption hierarchy already initialized' });
    }

    const sanitizedBackups = (Array.isArray(recoveryBackups) ? recoveryBackups : [])
      .filter((b) => b?.method && b?.encryptedArkBackup && b?.recoveryNonce)
      .map((b) => ({
        method: String(b.method), // 'recovery_secret' | 'password'
        ark_version: Number(arkVersion),
        encrypted_ark_backup: String(b.encryptedArkBackup),
        recovery_nonce: String(b.recoveryNonce),
        recovery_salt: b.recoverySalt ? String(b.recoverySalt) : null,
        kdf_parameters: b.kdfParameters || null,
        created_at: now,
        updated_at: now,
      }));

    const sanitizedMasterLock =
      masterLock?.masterRsaPublicKey &&
      masterLock?.encryptedMasterRsaPriv &&
      masterLock?.masterRsaPrivNonce &&
      masterLock?.masterRsaPrivSalt &&
      masterLock?.masterEncryptedRoot?.rsaWrappedKeyB64
        ? {
            masterRsaPublicKey: String(masterLock.masterRsaPublicKey),
            encryptedMasterRsaPriv: String(masterLock.encryptedMasterRsaPriv),
            masterRsaPrivNonce: String(masterLock.masterRsaPrivNonce),
            masterRsaPrivSalt: String(masterLock.masterRsaPrivSalt),
            kdfParameters: masterLock.kdfParameters || null,
            masterEncryptedRoot: {
              rsaWrappedKeyB64: String(masterLock.masterEncryptedRoot.rsaWrappedKeyB64),
              payloadIvB64: String(masterLock.masterEncryptedRoot.payloadIvB64),
              payloadCipherB64: String(masterLock.masterEncryptedRoot.payloadCipherB64),
            },
            arkVersion: Number(masterLock.arkVersion || arkVersion),
            vrkVersion: Number(masterLock.vrkVersion || 1),
            updatedAt: now,
          }
        : null;

    await accCol.updateOne(
      { user_id: userId },
      {
        $set: {
          user_id: userId,
          ark_version: Number(arkVersion),
          encryption_format: 'e2ee-v3',
          recovery_backups: sanitizedBackups,
          ...(sanitizedMasterLock ? { master_lock: sanitizedMasterLock } : {}),
          created_at: existingAcc?.created_at || now,
          updated_at: now,
        },
      },
      { upsert: true }
    );

    const vaultCol = await col('vault_key_metadata');
    for (const v of vaults) {
      await vaultCol.updateOne(
        { user_id: userId, vault_id: String(v.vaultId), key_version: Number(v.keyVersion || 1) },
        {
          $set: {
            id: `${userId}:${v.vaultId}:v${Number(v.keyVersion || 1)}`,
            user_id: userId,
            vault_id: String(v.vaultId),
            vault_type: String(v.vaultType),
            key_version: Number(v.keyVersion || 1),
            ark_version: Number(arkVersion),
            wrapped_vault_key: String(v.wrappedVaultKey),
            wrapping_nonce: String(v.wrappingNonce),
            status: 'active',
            created_at: now,
            revoked_at: null,
          },
        },
        { upsert: true }
      );
    }

    if (device?.deviceId && device?.publicKeyBox && device?.publicKeySign) {
      const devKeyCol = await col('device_key_metadata');
      await devKeyCol.updateOne(
        { user_id: userId, device_id: String(device.deviceId) },
        {
          $set: {
            id: `${userId}:${device.deviceId}`,
            user_id: userId,
            device_id: String(device.deviceId),
            device_name: String(device.deviceName || 'Primary Device').slice(0, 80),
            platform: String(device.platform || 'web').slice(0, 32),
            box_public_key: String(device.publicKeyBox),
            sign_public_key: String(device.publicKeySign),
            ...(device.publicKeyRsa ? { rsa_public_key: String(device.publicKeyRsa) } : {}),
            key_wrap_algorithm: String(device.keyWrapAlgorithm || (device.publicKeyRsa ? 'rsa-oaep-2048+x25519' : 'x25519')),
            fingerprint: String(device.fingerprint || '').slice(0, 64),
            hardware_security_level: String(device.hardwareSecurityLevel || 'webcrypto_non_extractable'),
            encrypted_key_envelope: device.encryptedKeyEnvelope ? String(device.encryptedKeyEnvelope) : null,
            ark_version: Number(arkVersion),
            enrollment_status: 'enrolled',
            last_authorized_at: now,
            created_at: now,
            revoked_at: null,
          },
        },
        { upsert: true }
      );
    }

    await recordSecurityEvent({
      userId,
      deviceId: device?.deviceId || null,
      eventType: 'E2EE_V3_HIERARCHY_INITIALIZED',
      ipAddress: req.ip,
      details: { arkVersion: Number(arkVersion), vaultCount: vaults.length, backupMethods: sanitizedBackups.map((b) => b.method) },
    });

    return res.status(201).json({ ok: true, arkVersion: Number(arkVersion) });
  } catch (err) {
    console.error('[Encryption] initialize error:', err);
    return res.status(500).json({ error: 'Failed to initialize encryption hierarchy' });
  }
});

/**
 * Retrieve encrypted key hierarchy metadata (never contains plaintext secrets).
 */
router.get('/metadata', async (req, res) => {
  try {
    const userId = req.session.userId;
    const accCol = await col('account_key_metadata');
    const vaultCol = await col('vault_key_metadata');
    const devKeyCol = await col('device_key_metadata');
    const secCol = await col('security_events');
    const cacheCol = await col('file_metadata_cache');
    const devicesCol = await col('devices');
    const recCol = await col('recovery_envelopes');

    const [accountMeta, vaults, devices, events, legacyRec, userDevices] = await Promise.all([
      accCol.findOne({ user_id: userId }),
      vaultCol.find({ user_id: userId }).sort({ key_version: -1 }).toArray(),
      devKeyCol.find({ user_id: userId }).sort({ created_at: -1 }).toArray(),
      secCol.find({ user_id: userId }).sort({ created_at: -1 }).limit(30).toArray(),
      recCol.findOne({ user_id: userId }),
      devicesCol.find({ user_id: userId }).toArray(),
    ]);

    const userDeviceIds = userDevices.map((d) => d.id);
    const allFiles = userDeviceIds.length > 0
      ? await cacheCol.find({ device_id: { $in: userDeviceIds }, is_dir: false }).toArray()
      : [];

    let v3Count = 0;
    let legacyV1V2Count = 0;
    let totalFiles = 0;
    for (const f of allFiles) {
      totalFiles += 1;
      if (f.encryption_version === 'e2ee-v3' || f.vault_id) {
        v3Count += 1;
      } else {
        legacyV1V2Count += 1;
      }
    }

    return res.json({
      userId: String(userId),
      initialized: Boolean(accountMeta),
      arkVersion: Number(accountMeta?.ark_version || 0),
      encryptionFormat: accountMeta?.encryption_format || (legacyRec ? 'e2ee-v2' : 'uninitialized'),
      recoveryBackups: (accountMeta?.recovery_backups || []).map((b) => ({
        method: b.method,
        arkVersion: b.ark_version,
        encryptedArkBackup: b.encrypted_ark_backup,
        recoveryNonce: b.recovery_nonce,
        recoverySalt: b.recovery_salt,
        kdfParameters: b.kdf_parameters,
        updatedAt: b.updated_at,
      })),
      hasLegacyRecovery: Boolean(legacyRec?.wrapped_vrk),
      masterLock: accountMeta?.master_lock || null,
      vaults: vaults.map((v) => ({
        vaultId: v.vault_id,
        vaultType: v.vault_type,
        keyVersion: Number(v.key_version || 1),
        arkVersion: Number(v.ark_version || 1),
        wrappedVaultKey: v.wrapped_vault_key,
        wrappingNonce: v.wrapping_nonce,
        status: v.status,
        createdAt: v.created_at,
        revokedAt: v.revoked_at || null,
      })),
      devices: devices.map((d) => ({
        deviceId: d.device_id,
        deviceName: d.device_name,
        platform: d.platform,
        boxPublicKey: d.box_public_key,
        signPublicKey: d.sign_public_key,
        rsaPublicKey: d.rsa_public_key || null,
        keyWrapAlgorithm: d.key_wrap_algorithm || (d.rsa_public_key ? 'rsa-oaep-2048+x25519' : 'x25519'),
        fingerprint: d.fingerprint,
        hardwareSecurityLevel: d.hardware_security_level,
        enrollmentStatus: d.enrollment_status,
        arkVersion: Number(d.ark_version || 1),
        hasEnvelope: Boolean(d.encrypted_key_envelope),
        encryptedKeyEnvelope: d.encrypted_key_envelope || null,
        lastAuthorizedAt: d.last_authorized_at,
        createdAt: d.created_at,
        revokedAt: d.revoked_at || null,
      })),
      stats: {
        totalFiles,
        v3EncryptedFiles: v3Count,
        legacyFiles: legacyV1V2Count,
        activeVaults: vaults.filter((v) => v.status === 'active').length,
      },
      securityEvents: events.map((e) => ({
        id: e.id,
        eventType: e.event_type,
        deviceId: e.device_id,
        details: e.details || {},
        createdAt: e.created_at,
      })),
    });
  } catch (err) {
    console.error('[Encryption] metadata error:', err);
    return res.status(500).json({ error: 'Failed to load encryption metadata' });
  }
});

/**
 * Add or update a recovery backup ('recovery_secret' or 'password').
 */
router.post('/recovery/backup', async (req, res) => {
  try {
    const userId = req.session.userId;
    const {
      method,
      arkVersion = 1,
      encryptedArkBackup,
      recoveryNonce,
      recoverySalt = null,
      kdfParameters = null,
    } = req.body || {};

    if (!['recovery_secret', 'password'].includes(String(method))) {
      return res.status(400).json({ error: 'method must be "recovery_secret" or "password"' });
    }
    if (!encryptedArkBackup || !recoveryNonce) {
      return res.status(400).json({ error: 'encryptedArkBackup and recoveryNonce are required' });
    }
    if (method === 'password' && (!recoverySalt || !kdfParameters?.alg)) {
      return res.status(400).json({ error: 'Password backup requires recoverySalt and versioned kdfParameters' });
    }

    const accCol = await col('account_key_metadata');
    const existing = await accCol.findOne({ user_id: userId });
    if (!existing) {
      return res.status(404).json({ error: 'Encryption hierarchy not initialized yet' });
    }

    const now = new Date();
    const backups = (existing.recovery_backups || []).filter((b) => b.method !== method);
    backups.push({
      method: String(method),
      ark_version: Number(arkVersion),
      encrypted_ark_backup: String(encryptedArkBackup),
      recovery_nonce: String(recoveryNonce),
      recovery_salt: recoverySalt ? String(recoverySalt) : null,
      kdf_parameters: kdfParameters || null,
      created_at: now,
      updated_at: now,
    });

    await accCol.updateOne(
      { user_id: userId },
      { $set: { recovery_backups: backups, updated_at: now } }
    );

    await recordSecurityEvent({
      userId,
      eventType: method === 'password' ? 'PASSWORD_RECOVERY_BACKUP_SAVED' : 'RECOVERY_SECRET_BACKUP_SAVED',
      ipAddress: req.ip,
      details: { arkVersion: Number(arkVersion) },
    });

    return res.json({ ok: true, method, backupCount: backups.length });
  } catch (err) {
    console.error('[Encryption] recovery backup error:', err);
    return res.status(500).json({ error: 'Failed to store recovery backup' });
  }
});

/**
 * Enroll or authorize a client device.
 */
router.post('/device/enroll', async (req, res) => {
  try {
    const userId = req.session.userId;
    const {
      deviceId,
      deviceName = 'Cloudora Client',
      platform = 'web',
      publicKeyBox,
      publicKeySign,
      publicKeyRsa = null,
      keyWrapAlgorithm = '',
      fingerprint = '',
      hardwareSecurityLevel = 'software',
      encryptedKeyEnvelope = null,
      arkVersion = 1,
      markEnrolled = false,
    } = req.body || {};

    if (!deviceId || !publicKeyBox || !publicKeySign) {
      return res.status(400).json({ error: 'deviceId, publicKeyBox, and publicKeySign are required' });
    }

    const devKeyCol = await col('device_key_metadata');
    const existing = await devKeyCol.findOne({ user_id: userId, device_id: String(deviceId) });
    if (existing?.enrollment_status === 'revoked') {
      return res.status(403).json({ error: 'Device has been revoked and cannot be re-enrolled under this ID' });
    }

    const now = new Date();
    const resolvedRsaPub = publicKeyRsa ? String(publicKeyRsa) : existing?.rsa_public_key || null;
    const resolvedAlgo = keyWrapAlgorithm
      ? String(keyWrapAlgorithm).slice(0, 48)
      : resolvedRsaPub
      ? 'rsa-oaep-2048+x25519'
      : 'x25519';
    const allUserDevices = await devKeyCol.find({ user_id: userId }).toArray();
    const hasActiveDevice = allUserDevices.some((d) => d.enrollment_status === 'enrolled' && d.device_id !== deviceId);
    const nextStatus =
      markEnrolled || (!hasActiveDevice && !publicKeyRsa && existing?.enrollment_status === 'enrolled') || Boolean(encryptedKeyEnvelope)
        ? 'enrolled'
        : existing?.enrollment_status || 'pending_approval';

    await devKeyCol.updateOne(
      { user_id: userId, device_id: String(deviceId) },
      {
        $set: {
          id: `${userId}:${deviceId}`,
          user_id: userId,
          device_id: String(deviceId).slice(0, 80),
          device_name: String(deviceName).slice(0, 80),
          platform: String(platform).slice(0, 32),
          box_public_key: String(publicKeyBox),
          sign_public_key: String(publicKeySign),
          ...(resolvedRsaPub ? { rsa_public_key: resolvedRsaPub } : {}),
          key_wrap_algorithm: resolvedAlgo,
          fingerprint: String(fingerprint).slice(0, 64),
          hardware_security_level: String(hardwareSecurityLevel).slice(0, 48),
          ...(encryptedKeyEnvelope !== null ? { encrypted_key_envelope: String(encryptedKeyEnvelope) } : {}),
          ark_version: Number(arkVersion),
          enrollment_status: nextStatus,
          last_authorized_at: now,
          created_at: existing?.created_at || now,
          revoked_at: null,
        },
      },
      { upsert: true }
    );

    await recordSecurityEvent({
      userId,
      deviceId,
      eventType: nextStatus === 'enrolled' ? 'DEVICE_ENROLLED' : 'DEVICE_ENROLLMENT_PENDING',
      ipAddress: req.ip,
      details: { platform, hardwareSecurityLevel, fingerprint },
    });

    return res.status(201).json({ ok: true, deviceId, enrollmentStatus: nextStatus });
  } catch (err) {
    console.error('[Encryption] enroll error:', err);
    return res.status(500).json({ error: 'Failed to enroll device' });
  }
});

/**
 * Revoke a device and strip its encrypted envelopes immediately.
 */
router.post('/device/revoke', async (req, res) => {
  try {
    const userId = req.session.userId;
    const { deviceId } = req.body || {};
    if (!deviceId) return res.status(400).json({ error: 'deviceId is required' });

    const now = new Date();
    const devKeyCol = await col('device_key_metadata');
    const keysCol = await col('device_keys');
    const envCol = await col('vault_envelopes');

    const resDev = await devKeyCol.updateOne(
      { user_id: userId, device_id: String(deviceId) },
      { $set: { enrollment_status: 'revoked', revoked_at: now }, $unset: { encrypted_key_envelope: '' } }
    );
    await keysCol.updateOne(
      { user_id: userId, device_id: String(deviceId) },
      { $set: { status: 'revoked', revoked_at: now } }
    );
    await envCol.deleteMany({ user_id: userId, target_device_id: String(deviceId) });

    if (resDev.matchedCount === 0) {
      return res.status(404).json({ error: 'Device enrollment record not found' });
    }

    await recordSecurityEvent({
      userId,
      deviceId,
      eventType: 'DEVICE_REVOKED',
      ipAddress: req.ip,
    });

    return res.json({ ok: true, deviceId, enrollmentStatus: 'revoked' });
  } catch (err) {
    console.error('[Encryption] revoke error:', err);
    return res.status(500).json({ error: 'Failed to revoke device' });
  }
});

router.get('/devices', async (req, res) => {
  try {
    const devKeyCol = await col('device_key_metadata');
    const rows = await devKeyCol.find({ user_id: req.session.userId }).sort({ created_at: -1 }).toArray();
    return res.json({
      devices: rows.map((d) => ({
        deviceId: d.device_id,
        deviceName: d.device_name,
        platform: d.platform,
        boxPublicKey: d.box_public_key,
        signPublicKey: d.sign_public_key,
        rsaPublicKey: d.rsa_public_key || null,
        keyWrapAlgorithm: d.key_wrap_algorithm || (d.rsa_public_key ? 'rsa-oaep-2048+x25519' : 'x25519'),
        fingerprint: d.fingerprint,
        hardwareSecurityLevel: d.hardware_security_level,
        enrollmentStatus: d.enrollment_status,
        hasEnvelope: Boolean(d.encrypted_key_envelope),
        arkVersion: Number(d.ark_version || 1),
        lastAuthorizedAt: d.last_authorized_at,
        revokedAt: d.revoked_at || null,
      })),
    });
  } catch {
    return res.status(500).json({ error: 'Failed to list enrolled devices' });
  }
});

/**
 * Rotate a single category vault key cleanly and atomically update rewrapped FEKs if provided.
 */
router.post('/vault/rotate', async (req, res) => {
  try {
    const userId = req.session.userId;
    const {
      vaultId,
      vaultType,
      arkVersion = 1,
      newKeyVersion,
      wrappedVaultKey,
      wrappingNonce,
      retirePrevious = false,
      rekeyFiles = [],
    } = req.body || {};

    if (!vaultId || !vaultType || !newKeyVersion || !wrappedVaultKey || !wrappingNonce) {
      return res.status(400).json({
        error: 'vaultId, vaultType, newKeyVersion, wrappedVaultKey, and wrappingNonce are required',
      });
    }

    const now = new Date();
    const vaultCol = await col('vault_key_metadata');
    await vaultCol.updateMany(
      { user_id: userId, vault_id: String(vaultId), status: 'active' },
      {
        $set: {
          status: retirePrevious ? 'revoked' : 'rotating',
          ...(retirePrevious ? { revoked_at: now } : {}),
        },
      }
    );

    await vaultCol.updateOne(
      { user_id: userId, vault_id: String(vaultId), key_version: Number(newKeyVersion) },
      {
        $set: {
          id: `${userId}:${vaultId}:v${Number(newKeyVersion)}`,
          user_id: userId,
          vault_id: String(vaultId),
          vault_type: String(vaultType),
          key_version: Number(newKeyVersion),
          ark_version: Number(arkVersion),
          wrapped_vault_key: String(wrappedVaultKey),
          wrapping_nonce: String(wrappingNonce),
          status: 'active',
          created_at: now,
          revoked_at: null,
        },
      },
      { upsert: true }
    );

    let rewrappedCount = 0;
    if (Array.isArray(rekeyFiles) && rekeyFiles.length > 0) {
      const cacheCol = await col('file_metadata_cache');
      const devicesCol = await col('devices');
      const userDevs = new Set((await devicesCol.find({ user_id: userId }).toArray()).map((d) => d.id));
      for (const rf of rekeyFiles) {
        const inferredDevId = rf?.deviceId || String(rf?.id || '').split(':')[0];
        if (!rf?.id || !userDevs.has(inferredDevId)) continue;
        const r = await cacheCol.updateOne(
          { id: String(rf.id) },
          {
            $set: {
              vault_id: String(vaultId),
              vault_key_version: Number(newKeyVersion),
              wrapped_fek: String(rf.wrappedFileKey),
              key_wrap_nonce: String(rf.keyWrapNonce),
              ...(rf.encryptionVersion ? { encryption_version: String(rf.encryptionVersion) } : {}),
              modified_at: now,
            },
          }
        );
        if (r.matchedCount > 0) rewrappedCount += 1;
      }
    }

    await recordSecurityEvent({
      userId,
      eventType: 'VAULT_KEY_ROTATED',
      ipAddress: req.ip,
      details: { vaultId, vaultType, newKeyVersion: Number(newKeyVersion), rewrappedCount },
    });

    return res.json({ ok: true, vaultId, newKeyVersion: Number(newKeyVersion), rewrappedCount });
  } catch (err) {
    console.error('[Encryption] vault rotate error:', err);
    return res.status(500).json({ error: 'Failed to rotate vault key' });
  }
});

/**
 * Retire a compromised/previous vault key version once migration is verified complete.
 */
router.post('/vault/retire', async (req, res) => {
  try {
    const userId = req.session.userId;
    const { vaultId, keyVersion } = req.body || {};
    if (!vaultId || !keyVersion) {
      return res.status(400).json({ error: 'vaultId and keyVersion are required' });
    }
    const vaultCol = await col('vault_key_metadata');
    const r = await vaultCol.updateOne(
      { user_id: userId, vault_id: String(vaultId), key_version: Number(keyVersion) },
      { $set: { status: 'revoked', revoked_at: new Date() } }
    );
    if (r.matchedCount === 0) return res.status(404).json({ error: 'Vault key version not found' });

    await recordSecurityEvent({
      userId,
      eventType: 'VAULT_KEY_RETIRED',
      ipAddress: req.ip,
      details: { vaultId, keyVersion: Number(keyVersion) },
    });
    return res.json({ ok: true, vaultId, keyVersion: Number(keyVersion), status: 'revoked' });
  } catch {
    return res.status(500).json({ error: 'Failed to retire vault key version' });
  }
});

/**
 * Root (ARK) + full compartment rotation, updating device envelopes and recovery backups.
 */
router.post('/keys/rotate', async (req, res) => {
  try {
    const userId = req.session.userId;
    const {
      newArkVersion,
      vaults = [],
      recoveryBackups = [],
      deviceEnvelopes = [],
      masterLock = null,
    } = req.body || {};

    if (!newArkVersion || !Array.isArray(vaults) || vaults.length < 4) {
      return res.status(400).json({ error: 'newArkVersion and updated category vaults are required' });
    }

    const now = new Date();
    const accCol = await col('account_key_metadata');
    const existingAcc = await accCol.findOne({ user_id: userId });

    const sanitizedBackups = (Array.isArray(recoveryBackups) ? recoveryBackups : [])
      .filter((b) => b?.method && b?.encryptedArkBackup && b?.recoveryNonce)
      .map((b) => ({
        method: String(b.method),
        ark_version: Number(newArkVersion),
        encrypted_ark_backup: String(b.encryptedArkBackup),
        recovery_nonce: String(b.recoveryNonce),
        recovery_salt: b.recoverySalt ? String(b.recoverySalt) : null,
        kdf_parameters: b.kdfParameters || null,
        created_at: now,
        updated_at: now,
      }));

    const sanitizedRotateMasterLock =
      masterLock?.masterRsaPublicKey &&
      masterLock?.encryptedMasterRsaPriv &&
      masterLock?.masterRsaPrivNonce &&
      masterLock?.masterRsaPrivSalt &&
      masterLock?.masterEncryptedRoot?.rsaWrappedKeyB64
        ? {
            masterRsaPublicKey: String(masterLock.masterRsaPublicKey),
            encryptedMasterRsaPriv: String(masterLock.encryptedMasterRsaPriv),
            masterRsaPrivNonce: String(masterLock.masterRsaPrivNonce),
            masterRsaPrivSalt: String(masterLock.masterRsaPrivSalt),
            kdfParameters: masterLock.kdfParameters || null,
            masterEncryptedRoot: {
              rsaWrappedKeyB64: String(masterLock.masterEncryptedRoot.rsaWrappedKeyB64),
              payloadIvB64: String(masterLock.masterEncryptedRoot.payloadIvB64),
              payloadCipherB64: String(masterLock.masterEncryptedRoot.payloadCipherB64),
            },
            arkVersion: Number(masterLock.arkVersion || newArkVersion),
            vrkVersion: Number(masterLock.vrkVersion || 1),
            updatedAt: now,
          }
        : null;

    await accCol.updateOne(
      { user_id: userId },
      {
        $set: {
          user_id: userId,
          ark_version: Number(newArkVersion),
          previous_ark_version: Number(existingAcc?.ark_version || 1),
          encryption_format: 'e2ee-v3',
          ...(sanitizedBackups.length > 0 ? { recovery_backups: sanitizedBackups } : {}),
          ...(sanitizedRotateMasterLock ? { master_lock: sanitizedRotateMasterLock } : {}),
          updated_at: now,
        },
      },
      { upsert: true }
    );

    const vaultCol = await col('vault_key_metadata');
    await vaultCol.updateMany(
      { user_id: userId, status: 'active' },
      { $set: { status: 'rotating' } }
    );

    for (const v of vaults) {
      await vaultCol.updateOne(
        { user_id: userId, vault_id: String(v.vaultId), key_version: Number(v.keyVersion || 1) },
        {
          $set: {
            id: `${userId}:${v.vaultId}:v${Number(v.keyVersion || 1)}`,
            user_id: userId,
            vault_id: String(v.vaultId),
            vault_type: String(v.vaultType),
            key_version: Number(v.keyVersion || 1),
            ark_version: Number(newArkVersion),
            wrapped_vault_key: String(v.wrappedVaultKey),
            wrapping_nonce: String(v.wrappingNonce),
            status: 'active',
            created_at: now,
            revoked_at: null,
          },
        },
        { upsert: true }
      );
    }

    const devKeyCol = await col('device_key_metadata');
    for (const env of deviceEnvelopes) {
      if (!env?.deviceId || !env?.encryptedKeyEnvelope) continue;
      await devKeyCol.updateOne(
        { user_id: userId, device_id: String(env.deviceId), enrollment_status: 'enrolled' },
        {
          $set: {
            encrypted_key_envelope: String(env.encryptedKeyEnvelope),
            ark_version: Number(newArkVersion),
            last_authorized_at: now,
          },
        }
      );
    }

    await recordSecurityEvent({
      userId,
      eventType: 'ARK_ROOT_KEY_ROTATED',
      ipAddress: req.ip,
      details: { newArkVersion: Number(newArkVersion), vaultCount: vaults.length },
    });

    return res.json({ ok: true, newArkVersion: Number(newArkVersion) });
  } catch (err) {
    console.error('[Encryption] root rotate error:', err);
    return res.status(500).json({ error: 'Failed to rotate root encryption keys' });
  }
});

/**
 * Batch rewrap/update file metadata during resumable migration or rotation without touching ciphertext.
 */
router.post('/file/rewrap', async (req, res) => {
  try {
    const userId = req.session.userId;
    const { updates = [] } = req.body || {};
    if (!Array.isArray(updates) || updates.length === 0) {
      return res.status(400).json({ error: 'updates array is required' });
    }
    const cacheCol = await col('file_metadata_cache');
    const devicesCol = await col('devices');
    const userDevs = new Set((await devicesCol.find({ user_id: userId }).toArray()).map((d) => d.id));
    const now = new Date();
    let updated = 0;

    for (const u of updates.slice(0, 200)) {
      if (!u?.deviceId || !userDevs.has(String(u.deviceId)) || !u?.entryId || !u?.wrappedFileKey) continue;
      const docId = `${u.deviceId}:${u.volumeKey || 'internal'}:${u.entryId}`;
      const r = await cacheCol.updateOne(
        { id: docId },
        {
          $set: {
            vault_id: String(u.vaultId),
            vault_key_version: Number(u.vaultKeyVersion || u.keyVersion || 1),
            wrapped_fek: String(u.wrappedFileKey),
            key_wrap_nonce: String(u.keyWrapNonce || ''),
            ...(u.encryptionVersion ? { encryption_version: String(u.encryptionVersion) } : {}),
            ...(u.integrityHash ? { integrity_hash: String(u.integrityHash) } : {}),
            migrated_at: now,
          },
        }
      );
      if (r.matchedCount > 0) updated += 1;
    }

    if (updated > 0) {
      await recordSecurityEvent({
        userId,
        eventType: 'FILES_REWRAPPED',
        ipAddress: req.ip,
        details: { updatedCount: updated },
      });
    }

    return res.json({ ok: true, updated });
  } catch (err) {
    console.error('[Encryption] file rewrap error:', err);
    return res.status(500).json({ error: 'Failed to rewrap file metadata' });
  }
});

/**
 * Log non-secret security/verification events from authorized clients.
 */
router.post('/events', async (req, res) => {
  try {
    const { eventType, deviceId = null, details = {} } = req.body || {};
    if (!eventType) return res.status(400).json({ error: 'eventType is required' });
    const ev = await recordSecurityEvent({
      userId: req.session.userId,
      deviceId,
      eventType: String(eventType).slice(0, 64),
      details,
      ipAddress: req.ip,
    });
    return res.status(201).json({ ok: true, id: ev.id });
  } catch {
    return res.status(500).json({ error: 'Failed to log security event' });
  }
});

router.get('/agent/plaintext-mode', async (req, res) => {
  try {
    const auth = String(req.headers.authorization || '');
    const token = auth.startsWith('Bearer ') ? auth.slice(7).trim() : '';
    if (!token) return res.status(401).json({ error: 'Missing device token' });
    const devicesCol = await col('devices');
    const devices = await devicesCol.find({ status: { $ne: 'revoked' } }).limit(50).toArray();
    let matchedDevice = null;
    for (const d of devices) {
      if (d.token_hash && await argon2.verify(d.token_hash, token).catch(() => false)) {
        matchedDevice = d;
        break;
      }
    }
    if (!matchedDevice) return res.status(401).json({ error: 'Invalid device token' });
    const usersCol = await col('users');
    const user = await usersCol.findOne({ id: matchedDevice.user_id });
    return res.json({ skipEncryption: Boolean(user?.skip_encryption) });
  } catch {
    return res.status(500).json({ error: 'Failed to load plaintext mode' });
  }
});

router.get('/plaintext-mode', requireAuth, async (req, res) => {
  try {
    const usersCol = await col('users');
    const user = await usersCol.findOne({ id: req.session.userId });
    return res.json({ skipEncryption: Boolean(user?.skip_encryption) });
  } catch {
    return res.status(500).json({ error: 'Failed to load plaintext mode' });
  }
});

router.put('/plaintext-mode', requireAuth, async (req, res) => {
  try {
    const skipEncryption = Boolean(req.body?.skipEncryption);
    const usersCol = await col('users');
    await usersCol.updateOne(
      { id: req.session.userId },
      { $set: { skip_encryption: skipEncryption, updated_at: new Date() } }
    );
    const pushedCount = notifyUserPlaintextMode(req.session.userId, skipEncryption);
    await recordSecurityEvent({
      userId: req.session.userId,
      eventType: 'PLAINTEXT_MODE_UPDATED',
      ipAddress: req.ip,
      details: { skipEncryption, pushedAgents: pushedCount },
    });
    return res.json({ ok: true, skipEncryption, pushedAgents: pushedCount });
  } catch {
    return res.status(500).json({ error: 'Failed to update plaintext mode' });
  }
});

export default router;
