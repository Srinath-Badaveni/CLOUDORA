import argon2 from 'argon2';
import crypto from 'crypto';
import { Router } from 'express';
import { config } from '../config.js';
import { col } from '../db/mongo.js';
import { requireAuth } from '../middleware/auth.js';
import { runDeliveryCleanup } from '../services/deliveryCleanup.js';
import { redisCoordinator } from '../services/redisCoordinator.js';
import { BackblazeB2EmergencyProvider } from '../services/storage/BackblazeB2EmergencyProvider.js';
import { DbbyteStorageProvider } from '../services/storage/DbbyteStorageProvider.js';
import { FilebaseStorageProvider } from '../services/storage/FilebaseStorageProvider.js';
import {
  evictOldestFilebaseObjects,
  getStagingUsageSummary,
  selectStagingProvider,
  setPrimaryStagingProvider,
} from '../services/storage/StorageProviderRouter.js';
import { TigrisStorageProvider } from '../services/storage/TigrisStorageProvider.js';
import { logAudit } from '../utils/audit.js';
import { isDeviceConnected, sendDeviceRpc } from '../ws/agentHub.js';
import { MSG } from '../ws/protocol.js';

const router = Router();

const VALID_TRANSITIONS = {
  QUEUED_LOCAL: new Set(['WAITING_UPLOAD', 'UPLOADING_TO_STAGING', 'FAILED_PERMANENT']),
  WAITING_FOR_STORAGE: new Set(['WAITING_UPLOAD', 'UPLOADING_TO_STAGING', 'FAILED_PERMANENT', 'EXPIRED']),
  WAITING_UPLOAD: new Set(['UPLOADING_TO_STAGING', 'STAGED', 'WAITING_FOR_AGENT', 'FAILED_RETRYABLE', 'EXPIRED']),
  UPLOADING_TO_STAGING: new Set(['STAGED', 'WAITING_FOR_AGENT', 'FAILED_RETRYABLE', 'FAILED_PERMANENT', 'EXPIRED']),
  STAGED: new Set(['WAITING_FOR_AGENT', 'AGENT_CONNECTED', 'DELIVERING', 'EXPIRED']),
  WAITING_FOR_AGENT: new Set(['AGENT_CONNECTED', 'DELIVERING', 'DELIVERED', 'FAILED_RETRYABLE', 'EXPIRED']),
  AGENT_CONNECTED: new Set(['DELIVERING', 'DELIVERED', 'FAILED_RETRYABLE', 'EXPIRED']),
  DELIVERING: new Set(['VERIFYING', 'DELIVERED', 'FAILED_RETRYABLE', 'FAILED_PERMANENT']),
  VERIFYING: new Set(['DELIVERED', 'FAILED_RETRYABLE', 'FAILED_PERMANENT']),
  FAILED_RETRYABLE: new Set(['WAITING_UPLOAD', 'WAITING_FOR_AGENT', 'DELIVERING', 'FAILED_PERMANENT', 'EXPIRED']),
  DELIVERED: new Set([]),
  FAILED_PERMANENT: new Set([]),
  EXPIRED: new Set([]),
};

function getProvider(providerName) {
  if (providerName === 'tigris') return new TigrisStorageProvider();
  if (providerName === 'dbbyte') return new DbbyteStorageProvider();
  if (providerName === 'filebase') return new FilebaseStorageProvider();
  if (providerName === 'b2_emergency') return new BackblazeB2EmergencyProvider();
  return null;
}

function canTransition(from, to) {
  if (from === to) return true;
  return Boolean(VALID_TRANSITIONS[from]?.has(to));
}

async function requireAuthOrAgentDevice(req, res, next) {
  if (req.session && req.session.userId) {
    req.authUserId = req.session.userId;
    return next();
  }
  const deviceId = String(req.headers['x-device-id'] || '').trim();
  const deviceToken = String(req.headers['x-device-token'] || '').trim();
  if (!deviceId || !deviceToken) {
    return res.status(401).json({ error: 'Authentication required' });
  }
  try {
    const devicesCol = await col('devices');
    const device = await devicesCol.findOne({ id: deviceId });
    if (!device || !device.token_hash) {
      return res.status(401).json({ error: 'Invalid device credentials' });
    }
    const valid = await argon2.verify(device.token_hash, deviceToken);
    if (!valid) {
      return res.status(401).json({ error: 'Invalid device credentials' });
    }
    req.authUserId = String(device.user_id);
    req.authDeviceId = String(device.id);
    return next();
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Device auth failed' });
  }
}

async function assertUserOwnsDevice(userId, deviceId) {
  const devicesCol = await col('devices');
  const dev = await devicesCol.findOne({ id: String(deviceId), user_id: userId });
  if (!dev) {
    throw Object.assign(new Error('Device not found'), { status: 404 });
  }
  if (dev.status === 'revoked') {
    throw Object.assign(new Error('Device revoked'), { status: 403 });
  }
  return dev;
}

// Provider storage & request budget monitor
router.get('/usage', requireAuthOrAgentDevice, async (_req, res) => {
  try {
    const summary = await getStagingUsageSummary();
    return res.json({
      ...summary,
      redis: redisCoordinator.status(),
      retentionDays: config.staging.retentionDays,
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to read provider usage' });
  }
});

// Switch Primary Tier 1 staging provider between Tigris, DBByte, and Filebase anytime
router.post('/routing/primary', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const { primaryProvider } = req.body || {};
    if (primaryProvider !== 'tigris' && primaryProvider !== 'dbbyte' && primaryProvider !== 'filebase') {
      return res.status(400).json({ error: 'primaryProvider must be "tigris", "dbbyte", or "filebase"' });
    }
    const active = await setPrimaryStagingProvider(primaryProvider);
    const summary = await getStagingUsageSummary();
    return res.json({ ok: true, primaryProvider: active, routing: summary.routing });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to switch primary provider' });
  }
});

// List delivery jobs for the authenticated user
router.get('/jobs', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const jobsCol = await col('delivery_jobs');
    const jobs = await jobsCol
      .find({ user_id: req.authUserId })
      .sort({ created_at: -1 })
      .limit(100)
      .toArray();
    return res.json({ jobs });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load delivery jobs' });
  }
});

// Agent HTTP polling fallback for pending deliveries (used on reconnect or if WS notification missed)
router.get('/jobs/pending', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const deviceId = String(req.query.deviceId || req.authDeviceId || '');
    if (!deviceId) return res.status(400).json({ error: 'deviceId is required' });
    await assertUserOwnsDevice(req.authUserId, deviceId);

    const jobsCol = await col('delivery_jobs');
    const jobs = await jobsCol
      .find({
        user_id: req.authUserId,
        dest_device_id: deviceId,
        status: { $in: ['STAGED', 'WAITING_FOR_AGENT', 'AGENT_CONNECTED', 'FAILED_RETRYABLE'] },
      })
      .sort({ created_at: 1 })
      .limit(50)
      .toArray();
    return res.json({ jobs });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to fetch pending deliveries' });
  }
});

/**
 * Create an offline-first encrypted delivery job (idempotent by userId + idempotencyKey).
 * Enforces priority: Direct (if online & requested) -> Tigris -> Wait -> B2 emergency fallback (only if enabled).
 */
router.post('/jobs', requireAuth, async (req, res) => {
  try {
    const {
      sourceDeviceId = 'web-client',
      destDeviceId,
      volumeKey = 'internal',
      fileId,
      parentId = 'root',
      idempotencyKey,
      encryptionVersion = 'e2ee-v1',
      keyVersion = 1,
      wrappedFek,
      keyWrapNonce = '',
      vaultId = '',
      frameSize = 0,
      integrityHash = '',
      streamHeader = '',
      encryptedMeta,
      plainSize = 0,
      encryptedSize = 0,
      plainSha256 = '',
      mimeCategory = 'file',
      multipartParts = 1,
      allowEmergencyFallback = false,
    } = req.body || {};

    if (!destDeviceId || !fileId || !wrappedFek || !encryptedMeta) {
      return res.status(400).json({
        error: 'destDeviceId, fileId, wrappedFek, and encryptedMeta are required',
      });
    }
    await assertUserOwnsDevice(req.session.userId, destDeviceId);

    const jobsCol = await col('delivery_jobs');
    const idemKey = String(idempotencyKey || `${destDeviceId}:${volumeKey}:${fileId}`);
    const existing = await jobsCol.findOne({ user_id: req.session.userId, idempotency_key: idemKey });
    if (existing) {
      const retryableFailed = new Set([
        'WAITING_FOR_STORAGE',
        'FAILED_RETRYABLE',
        'FAILED_PERMANENT',
        'EXPIRED',
      ]);
      if (retryableFailed.has(existing.status)) {
        // Clear stale failed/waiting job so re-upload re-evaluates live storage & issues a fresh uploadUrl
        await jobsCol.deleteOne({ id: existing.id });
      } else {
        const cacheCol = await col('file_metadata_cache');
        const stillIndexed = await cacheCol.findOne({
          id: `${destDeviceId}:${volumeKey}:${existing.file_id}`,
        });
        if (['DELIVERED', 'STAGED', 'WAITING_FOR_AGENT', 'AGENT_CONNECTED'].includes(existing.status) && !stillIndexed) {
          await jobsCol.deleteOne({ id: existing.id });
        } else {
          let retryUploadUrl = '';
          let latestJob = existing;
          if (
            (existing.status === 'UPLOADING_TO_STAGING' || existing.status === 'WAITING_UPLOAD') &&
            existing.provider &&
            existing.object_key
          ) {
            if (String(wrappedFek) !== String(existing.wrapped_fek)) {
              const updateFields = {
                file_id: String(fileId),
                parent_id: String(parentId),
                encryption_version: String(encryptionVersion),
                key_version: Number(keyVersion || 1),
                wrapped_fek: String(wrappedFek),
                stream_header: String(streamHeader || ''),
                encrypted_meta: String(encryptedMeta),
                plain_size: Number(plainSize || 0),
                encrypted_size: Number(encryptedSize || 0),
                ...(plainSha256 ? { plain_sha256: String(plainSha256).toLowerCase() } : {}),
                mime_category: String(mimeCategory || 'file'),
                updated_at: new Date(),
              };
              await jobsCol.updateOne({ id: existing.id }, { $set: updateFields });
              latestJob = { ...existing, ...updateFields };
            }

            const prov = getProvider(existing.provider);
            if (prov && prov.isConfigured()) {
              retryUploadUrl = await prov.presignUpload({
                objectKey: existing.object_key,
                expiresSec: 1800,
                contentLength: Number(encryptedSize || 0),
              });
            }
          }
          return res.status(200).json({
            deduplicated: true,
            job: latestJob,
            ...(retryUploadUrl ? { uploadUrl: retryUploadUrl, provider: existing.provider } : {}),
          });
        }
      }
    }

    const destOnline = isDeviceConnected(String(destDeviceId));
    const selection = await selectStagingProvider({
      encryptedSize: Number(encryptedSize),
      destOnline,
      allowEmergencyFallback: Boolean(allowEmergencyFallback),
    });
    if (selection.ok && selection.providerName === 'filebase') {
      await evictOldestFilebaseObjects(req.session.userId, Number(encryptedSize || 0));
    }

    const jobId = crypto.randomUUID();
    const now = new Date();
    const expiresAt = new Date(now.getTime() + config.staging.retentionDays * 24 * 60 * 60 * 1000);

    if (!selection.ok) {
      const waitingDoc = {
        id: jobId,
        user_id: req.session.userId,
        source_device_id: String(sourceDeviceId),
        dest_device_id: String(destDeviceId),
        volume_key: String(volumeKey),
        file_id: String(fileId),
        parent_id: String(parentId),
        idempotency_key: idemKey,
        provider: null,
        object_key: '',
        multipart_upload_id: null,
        encryption_version: String(encryptionVersion),
        key_version: Number(keyVersion || 1),
        wrapped_fek: String(wrappedFek),
        stream_header: String(streamHeader || ''),
        encrypted_meta: String(encryptedMeta),
        plain_size: Number(plainSize || 0),
        encrypted_size: Number(encryptedSize || 0),
        plain_sha256: String(plainSha256 || '').toLowerCase(),
        mime_category: String(mimeCategory || 'file'),
        status: 'WAITING_FOR_STORAGE',
        retry_count: 0,
        last_error: selection.reason,
        exceeds_free_allowance: Boolean(selection.exceedsFreeAllowance),
        staging_cleaned: false,
        created_at: now,
        updated_at: now,
        expires_at: expiresAt,
      };
      await jobsCol.insertOne(waitingDoc);
      return res.status(202).json({
        waiting: true,
        reason: selection.reason,
        exceedsFreeAllowance: Boolean(selection.exceedsFreeAllowance),
        job: waitingDoc,
      });
    }

    const prefix = selection.providerName === 'b2_emergency' ? 'emergency-staging' : 'staging';
    const objectKey = `${prefix}/${req.session.userId}/${jobId}/${String(fileId).replace(/[^a-zA-Z0-9_-]/g, '')}`;

    let uploadUrl = '';
    let multipartUploadId = null;
    let partUrls = [];

    if (Number(multipartParts) > 1 && selection.providerName === 'tigris') {
      const mp = await selection.provider.initMultipart({ objectKey });
      multipartUploadId = mp.uploadId;
      const partCount = Math.min(1000, Math.max(2, Number(multipartParts)));
      for (let p = 1; p <= partCount; p += 1) {
        const pUrl = await selection.provider.presignPart({
          objectKey,
          uploadId: multipartUploadId,
          partNumber: p,
          expiresSec: 1800,
        });
        partUrls.push({ partNumber: p, uploadUrl: pUrl });
      }
    } else {
      uploadUrl = await selection.provider.presignUpload({
        objectKey,
        expiresSec: 1800,
        contentLength: Number(encryptedSize || 0),
      });
    }

    const jobDoc = {
      id: jobId,
      user_id: req.session.userId,
      source_device_id: String(sourceDeviceId),
      dest_device_id: String(destDeviceId),
      volume_key: String(volumeKey),
      file_id: String(fileId),
      parent_id: String(parentId),
      idempotency_key: idemKey,
      provider: selection.providerName,
      object_key: objectKey,
      multipart_upload_id: multipartUploadId,
      encryption_version: String(encryptionVersion),
      key_version: Number(keyVersion || 1),
      wrapped_fek: String(wrappedFek),
      ...(keyWrapNonce ? { key_wrap_nonce: String(keyWrapNonce) } : {}),
      ...(vaultId ? { vault_id: String(vaultId) } : {}),
      ...(frameSize ? { frame_size: Number(frameSize) } : {}),
      ...(integrityHash ? { integrity_hash: String(integrityHash) } : {}),
      stream_header: String(streamHeader || ''),
      encrypted_meta: String(encryptedMeta),
      plain_size: Number(plainSize || 0),
      encrypted_size: Number(encryptedSize || 0),
      plain_sha256: String(plainSha256 || '').toLowerCase(),
      mime_category: String(mimeCategory || 'file'),
      status: 'UPLOADING_TO_STAGING',
      retry_count: 0,
      last_error: selection.fallbackReason || null,
      fallback_reason: selection.fallbackReason || null,
      staging_cleaned: false,
      created_at: now,
      updated_at: now,
      expires_at: expiresAt,
    };
    await jobsCol.insertOne(jobDoc);

    await logAudit({
      userId: req.session.userId,
      deviceId: destDeviceId,
      eventType: 'DELIVERY_JOB_CREATED',
      ipAddress: req.ip,
      details: { jobId, provider: selection.providerName, encryptedSize: Number(encryptedSize || 0) },
    });

    return res.status(201).json({
      job: jobDoc,
      provider: selection.providerName,
      uploadUrl,
      multipartUploadId,
      partUrls,
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to create delivery job' });
  }
});

// Streaming encrypted proxy upload fallback when browser CORS blocks direct PUT (e.g. Filebase OPTIONS 403)
router.put('/jobs/:id/proxy-upload', requireAuth, async (req, res) => {
  try {
    const jobsCol = await col('delivery_jobs');
    const job = await jobsCol.findOne({ id: req.params.id, user_id: req.session.userId });
    if (!job) return res.status(404).json({ error: 'Delivery job not found' });
    if (!job.provider || !job.object_key) {
      return res.status(400).json({ error: 'Delivery job has no staging target' });
    }
    const provider = getProvider(job.provider);
    if (!provider || !provider.isConfigured()) {
      return res.status(503).json({ error: 'Staging provider is not configured' });
    }
    const uploadUrl = await provider.presignUpload({
      objectKey: job.object_key,
      expiresSec: 900,
      contentLength: Number(job.encrypted_size || 0),
    });
    const headers = { 'Content-Type': 'text/plain' };
    if (req.headers['content-length']) {
      headers['Content-Length'] = String(req.headers['content-length']);
    }
    const upRes = await fetch(uploadUrl, {
      method: 'PUT',
      headers,
      body: req,
      duplex: 'half',
    });
    if (!upRes.ok) {
      const txt = await upRes.text().catch(() => '');
      return res.status(upRes.status).json({ error: txt || `Upstream staging upload failed (${upRes.status})` });
    }
    return res.json({ ok: true, provider: job.provider });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Proxy staging upload failed' });
  }
});

// Complete Tigris multipart upload before marking job STAGED
router.post('/jobs/:id/multipart-complete', requireAuth, async (req, res) => {
  try {
    const jobsCol = await col('delivery_jobs');
    const job = await jobsCol.findOne({ id: req.params.id, user_id: req.session.userId });
    if (!job) return res.status(404).json({ error: 'Delivery job not found' });
    if (!job.multipart_upload_id) return res.status(400).json({ error: 'Job is not a multipart upload' });

    const { parts = [] } = req.body || {};
    const provider = getProvider(job.provider);
    if (!provider) return res.status(503).json({ error: 'Provider unavailable' });

    await provider.completeMultipart({
      objectKey: job.object_key,
      uploadId: job.multipart_upload_id,
      parts,
    });
    return res.json({ ok: true });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Multipart complete failed' });
  }
});

// Mark encrypted staging upload complete and notify destination Agent if online
router.post('/jobs/:id/staged', requireAuth, async (req, res) => {
  try {
    const jobsCol = await col('delivery_jobs');
    const job = await jobsCol.findOne({ id: req.params.id, user_id: req.session.userId });
    if (!job) return res.status(404).json({ error: 'Delivery job not found' });
    if (!canTransition(job.status, 'WAITING_FOR_AGENT')) {
      return res.status(409).json({ error: `Invalid transition from ${job.status}` });
    }

    const destOnline = isDeviceConnected(job.dest_device_id);
    const nextStatus = destOnline ? 'AGENT_CONNECTED' : 'WAITING_FOR_AGENT';
    const now = new Date();
    await jobsCol.updateOne(
      { id: job.id },
      { $set: { status: nextStatus, staged_at: now, updated_at: now } }
    );

    if (job.file_id && job.encrypted_meta) {
      const cacheCol = await col('file_metadata_cache');
      await cacheCol.updateOne(
        { id: `${job.dest_device_id}:${job.volume_key}:${job.file_id}` },
        {
          $set: {
            size: Number(job.encrypted_size || job.plain_size || 0),
            plain_size: Number(job.plain_size || 0),
            modified_at: now,
            encryption_version: job.encryption_version || 'e2ee-v2',
            key_version: Number(job.key_version || 1),
            ...(job.vault_key_version ? { vault_key_version: Number(job.vault_key_version) } : {}),
            wrapped_fek: job.wrapped_fek || '',
            ...(job.key_wrap_nonce ? { key_wrap_nonce: job.key_wrap_nonce } : {}),
            ...(job.vault_id ? { vault_id: job.vault_id } : {}),
            ...(job.frame_size ? { frame_size: job.frame_size } : {}),
            ...(job.integrity_hash ? { integrity_hash: job.integrity_hash } : {}),
            stream_header: job.stream_header || '',
            encrypted_meta: job.encrypted_meta,
            cached_at: now,
          },
          $setOnInsert: {
            id: `${job.dest_device_id}:${job.volume_key}:${job.file_id}`,
            user_id: req.session.userId,
            device_id: job.dest_device_id,
            volume_key: job.volume_key,
            entry_id: job.file_id,
            parent_id: job.parent_id || 'root',
            relative_path: '',
            storage_backend: 'staged',
            is_dir: false,
          },
        },
        { upsert: true }
      );
      const devicesCol = await col('devices');
      await devicesCol.updateOne(
        { id: job.dest_device_id },
        { $inc: { catalog_version: 1 } }
      );
    }

    if (destOnline) {
      sendDeviceRpc(
        job.dest_device_id,
        {
          type: MSG.DELIVERY_AVAILABLE,
          jobId: job.id,
          volumeKey: job.volume_key,
          fileId: job.file_id,
          provider: job.provider,
        },
        15000
      ).catch(() => {});
    }
    await redisCoordinator.publish(`user:${req.session.userId}:delivery`, {
      jobId: job.id,
      status: nextStatus,
    });

    return res.json({ ok: true, status: nextStatus, destOnline });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to mark staged' });
  }
});

// Issue short-lived presigned download URL for destination Agent
router.post('/jobs/:id/download-url', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const jobsCol = await col('delivery_jobs');
    const query = { id: req.params.id, user_id: req.authUserId };
    if (req.authDeviceId) query.dest_device_id = req.authDeviceId;
    const job = await jobsCol.findOne(query);
    if (!job) return res.status(404).json({ error: 'Delivery job not found' });
    const provider = getProvider(job.provider);
    if (!provider || !job.object_key) {
      return res.status(503).json({ error: 'Staging provider unavailable' });
    }

    const downloadUrl = await provider.presignDownload({ objectKey: job.object_key, expiresSec: 900 });
    await jobsCol.updateOne({ id: job.id }, { $set: { status: 'DELIVERING', updated_at: new Date() } });

    return res.json({
      downloadUrl,
      provider: job.provider,
      objectKey: job.object_key,
      encryptionVersion: job.encryption_version,
      keyVersion: job.key_version,
      vaultKeyVersion: job.vault_key_version || job.key_version || 1,
      wrappedFek: job.wrapped_fek,
      keyWrapNonce: job.key_wrap_nonce || '',
      vaultId: job.vault_id || '',
      userId: String(req.authUserId),
      frameSize: job.frame_size || 0,
      integrityHash: job.integrity_hash || '',
      streamHeader: job.stream_header,
      encryptedMeta: job.encrypted_meta,
      plainSize: job.plain_size,
      encryptedSize: job.encrypted_size,
      plainSha256: job.plain_sha256,
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to generate download URL' });
  }
});

// Acknowledge verified original-format delivery on Agent and trigger prompt staging cleanup
router.post('/jobs/:id/ack', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const { verifiedSha256 = '', localPath = '', immediateCleanup = true } = req.body || {};
    const jobsCol = await col('delivery_jobs');
    const query = { id: req.params.id, user_id: req.authUserId };
    if (req.authDeviceId) query.dest_device_id = req.authDeviceId;
    const job = await jobsCol.findOne(query);
    if (!job) return res.status(404).json({ error: 'Delivery job not found' });

    if (job.plain_sha256 && verifiedSha256 && job.plain_sha256 !== String(verifiedSha256).toLowerCase()) {
      await jobsCol.updateOne(
        { id: job.id },
        {
          $set: {
            status: 'FAILED_RETRYABLE',
            last_error: 'SHA-256 verification mismatch on destination Agent',
            retry_count: (job.retry_count || 0) + 1,
            updated_at: new Date(),
          },
        }
      );
      return res.status(422).json({ error: 'Checksum mismatch' });
    }

    const now = new Date();
    const provider = getProvider(job.provider);
    let stagingCleaned = false;
    if (immediateCleanup && provider && job.object_key) {
      stagingCleaned = await provider.deleteObject(job.object_key);
    }

    await jobsCol.updateOne(
      { id: job.id },
      {
        $set: {
          status: 'DELIVERED',
          local_path: String(localPath || ''),
          delivered_at: now,
          staging_cleaned: stagingCleaned,
          cleaned_at: stagingCleaned ? now : null,
          updated_at: now,
        },
      }
    );

    if (job.file_id && job.encrypted_meta) {
      const cacheCol = await col('file_metadata_cache');
      if (localPath) {
        await cacheCol.deleteMany({
          device_id: job.dest_device_id,
          volume_key: job.volume_key,
          relative_path: String(localPath),
          is_dir: false,
          entry_id: { $ne: job.file_id },
        });
      }
      const existingCache = await cacheCol.findOne({ id: `${job.dest_device_id}:${job.volume_key}:${job.file_id}` });
      await cacheCol.updateOne(
        { id: `${job.dest_device_id}:${job.volume_key}:${job.file_id}` },
        {
          $set: {
            id: `${job.dest_device_id}:${job.volume_key}:${job.file_id}`,
            user_id: req.authUserId,
            device_id: job.dest_device_id,
            volume_key: job.volume_key,
            entry_id: job.file_id,
            parent_id: job.parent_id || 'root',
            relative_path: String(localPath || ''),
            storage_backend: existingCache?.b2_head_key ? 'hybrid' : 'agent',
            is_dir: false,
            size: Number(job.encrypted_size || job.plain_size || 0),
            plain_size: Number(job.plain_size || 0),
            modified_at: now,
            encryption_version:
              job.encryption_version === 'e2ee-v3'
                ? 'e2ee-v3'
                : String(localPath || '').startsWith('.cloudora-vault/')
                ? (job.encryption_version || 'e2ee-v2')
                : 'e2ee-v2',
            key_version: Number(job.key_version || 1),
            wrapped_fek: job.wrapped_fek || '',
            ...(job.key_wrap_nonce ? { key_wrap_nonce: job.key_wrap_nonce } : {}),
            ...(job.vault_id ? { vault_id: job.vault_id } : {}),
            ...(job.frame_size ? { frame_size: job.frame_size } : {}),
            ...(job.integrity_hash ? { integrity_hash: job.integrity_hash } : {}),
            stream_header:
              job.encryption_version === 'e2ee-v3' || String(localPath || '').startsWith('.cloudora-vault/')
                ? (job.stream_header || '')
                : '',
            encrypted_meta: job.encrypted_meta,
            cached_at: now,
          },
        },
        { upsert: true }
      );
    }

    await logAudit({
      userId: req.authUserId,
      deviceId: job.dest_device_id,
      eventType: 'DELIVERY_JOB_ACKED',
      ipAddress: req.ip,
      details: { jobId: job.id, provider: job.provider, stagingCleaned },
    });

    return res.json({ ok: true, status: 'DELIVERED', stagingCleaned });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to acknowledge delivery' });
  }
});

// Report recoverable or permanent delivery failure
router.post('/jobs/:id/fail', requireAuth, async (req, res) => {
  try {
    const { error = 'Delivery failed', permanent = false } = req.body || {};
    const jobsCol = await col('delivery_jobs');
    const job = await jobsCol.findOne({ id: req.params.id, user_id: req.session.userId });
    if (!job) return res.status(404).json({ error: 'Delivery job not found' });

    const errStr = String(error || '');
    const isCryptoMismatch =
      /Authentication failed|Corrupt v2 chunk|INVALID_FRAME_LENGTH/i.test(errStr);
    const retries = (job.retry_count || 0) + 1;
    const nextStatus = permanent || isCryptoMismatch || retries >= 8 ? 'FAILED_PERMANENT' : 'FAILED_RETRYABLE';
    await jobsCol.updateOne(
      { id: job.id },
      {
        $set: {
          status: nextStatus,
          retry_count: retries,
          last_error: String(error).slice(0, 512),
          updated_at: new Date(),
        },
      }
    );
    return res.json({ ok: true, status: nextStatus, retryCount: retries });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to record failure' });
  }
});

// Long-term Filebase LRU cache endpoints (optional & zero-knowledge)
router.post('/filebase/cache-init', requireAuth, async (req, res) => {
  try {
    const fb = new FilebaseStorageProvider();
    if (!fb.isConfigured()) {
      return res.status(503).json({ error: 'Filebase is not configured', code: 'FILEBASE_NOT_CONFIGURED' });
    }
    const { deviceId, volumeKey = 'internal', fileId, encryptedSize = 0 } = req.body || {};
    if (!deviceId || !fileId) {
      return res.status(400).json({ error: 'deviceId and fileId are required' });
    }
    await assertUserOwnsDevice(req.session.userId, deviceId);
    const incoming = Math.max(0, Number(encryptedSize) || 0);
    if (incoming > config.filebase.maxQuotaBytes) {
      return res.status(507).json({ error: 'File exceeds Filebase quota', code: 'STORAGE_QUOTA_EXCEEDED' });
    }
    await evictOldestFilebaseObjects(req.session.userId, incoming);
    const cleanFileId = String(fileId).replace(/[^A-Za-z0-9_-]/g, '');
    const objectKey = `cache/${req.session.userId}/${deviceId}/${cleanFileId}.clde2`;
    const uploadUrl = await fb.presignUpload({ objectKey, expiresSec: 900, contentLength: incoming });
    return res.status(201).json({ objectKey, uploadUrl, fileId: cleanFileId, volumeKey });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Filebase cache init failed' });
  }
});

// Streaming encrypted proxy upload fallback for Filebase LRU cache when browser CORS blocks OPTIONS
router.put('/filebase/proxy-upload', requireAuth, async (req, res) => {
  try {
    const fb = new FilebaseStorageProvider();
    if (!fb.isConfigured()) {
      return res.status(503).json({ error: 'Filebase is not configured', code: 'FILEBASE_NOT_CONFIGURED' });
    }
    const objectKey = String(req.query.objectKey || '');
    const expectedPrefix = `cache/${req.session.userId}/`;
    if (!objectKey.startsWith(expectedPrefix) || objectKey.includes('..')) {
      return res.status(400).json({ error: 'Invalid Filebase objectKey' });
    }
    const uploadUrl = await fb.presignUpload({ objectKey, expiresSec: 900 });
    const headers = { 'Content-Type': 'text/plain' };
    if (req.headers['content-length']) {
      headers['Content-Length'] = String(req.headers['content-length']);
    }
    const upRes = await fetch(uploadUrl, {
      method: 'PUT',
      headers,
      body: req,
      duplex: 'half',
    });
    if (!upRes.ok) {
      const txt = await upRes.text().catch(() => '');
      return res.status(upRes.status).json({ error: txt || `Filebase proxy upload failed (${upRes.status})` });
    }
    return res.json({ ok: true, objectKey });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Filebase proxy upload failed' });
  }
});

router.post('/filebase/cache-complete', requireAuth, async (req, res) => {
  try {
    const { deviceId, volumeKey = 'internal', fileId, objectKey, encryptedSize = 0 } = req.body || {};
    if (!deviceId || !fileId || !objectKey) {
      return res.status(400).json({ error: 'deviceId, fileId, and objectKey are required' });
    }
    await assertUserOwnsDevice(req.session.userId, deviceId);
    const cacheCol = await col('file_metadata_cache');
    const now = new Date();
    await cacheCol.updateOne(
      { id: `${deviceId}:${volumeKey}:${fileId}` },
      {
        $set: {
          filebase_object_key: String(objectKey),
          filebase_size: Number(encryptedSize || 0),
          filebase_last_accessed_at: now,
        },
        $unset: {
          filebase_pin_requested: '',
          filebase_pin_requested_at: '',
        },
      }
    );
    return res.json({ ok: true });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Filebase cache complete failed' });
  }
});

// List all files currently stored in Filebase LRU cache or pending pin sync
router.get('/filebase/cached', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const cacheCol = await col('file_metadata_cache');
    const docs = await cacheCol
      .find({
        user_id: req.authUserId,
        $or: [
          { filebase_object_key: { $exists: true, $ne: '' } },
          { filebase_pin_requested: true },
        ],
      })
      .sort({ filebase_last_accessed_at: -1, filebase_pin_requested_at: -1, cached_at: -1 })
      .toArray();
    return res.json({
      items: docs.map((d) => ({
        id: d.id,
        deviceId: d.device_id,
        volumeKey: d.volume_key || 'internal',
        fileId: d.entry_id || d.id,
        name: d.name || d.path || d.entry_id || d.id,
        size: Number(d.filebase_size || d.size || 0),
        objectKey: d.filebase_object_key || '',
        state: d.filebase_object_key ? 'cached' : 'pending',
        lastAccessedAt: d.filebase_last_accessed_at || '',
        pinRequested: Boolean(d.filebase_pin_requested),
        pinRequestedAt: d.filebase_pin_requested_at || '',
      })),
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to list Filebase cached files' });
  }
});

// Mark one or more files as Important / Pin to Filebase (queues if Agent is offline)
router.post('/filebase/pin', requireAuth, async (req, res) => {
  try {
    const rawItems = Array.isArray(req.body?.items) ? req.body.items : [req.body || {}];
    const pinned = req.body?.pinned !== false;
    const cacheCol = await col('file_metadata_cache');
    const now = new Date();
    let updated = 0;

    for (const item of rawItems) {
      const { deviceId, volumeKey = 'internal', fileId, name, size } = item || {};
      if (!deviceId || !fileId) continue;
      await assertUserOwnsDevice(req.session.userId, deviceId);
      const docId = `${deviceId}:${volumeKey}:${fileId}`;
      if (pinned) {
        await cacheCol.updateOne(
          { id: docId },
          {
            $set: {
              filebase_pin_requested: true,
              filebase_pin_requested_at: now,
            },
            $setOnInsert: {
              id: docId,
              user_id: req.session.userId,
              device_id: String(deviceId),
              volume_key: String(volumeKey),
              entry_id: String(fileId),
              name: String(name || fileId),
              size: Number(size || 0),
              storage_backend: 'agent',
              cached_at: now,
            },
          },
          { upsert: true }
        );
      } else {
        await cacheCol.updateOne(
          { id: docId, user_id: req.session.userId },
          {
            $unset: {
              filebase_pin_requested: '',
              filebase_pin_requested_at: '',
            },
          }
        );
      }
      updated += 1;
    }

    return res.json({ ok: true, updated, pinned });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to update Filebase pin' });
  }
});

// Pending pin requests for an Agent that just came back online
router.get('/filebase/pending-pins', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const deviceId = req.agentDevice ? req.agentDevice.id : String(req.query.deviceId || '');
    const cacheCol = await col('file_metadata_cache');
    const query = {
      user_id: req.session.userId,
      filebase_pin_requested: true,
      $or: [{ filebase_object_key: { $exists: false } }, { filebase_object_key: '' }],
    };
    if (deviceId) query.device_id = deviceId;
    const docs = await cacheCol.find(query).sort({ filebase_pin_requested_at: 1 }).toArray();
    return res.json({
      items: docs.map((d) => ({
        id: d.id,
        deviceId: d.device_id,
        volumeKey: d.volume_key || 'internal',
        fileId: d.entry_id || d.id,
        name: d.name || d.entry_id || d.id,
        size: Number(d.size || 0),
      })),
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to list pending Filebase pins' });
  }
});

// Presigned download URL from Filebase (refreshes LRU timestamp)
router.post('/filebase/download-url', requireAuth, async (req, res) => {
  try {
    const fb = new FilebaseStorageProvider();
    if (!fb.isConfigured()) {
      return res.status(503).json({ error: 'Filebase is not configured', code: 'FILEBASE_NOT_CONFIGURED' });
    }
    const { deviceId, volumeKey = 'internal', fileId } = req.body || {};
    if (!deviceId || !fileId) {
      return res.status(400).json({ error: 'deviceId and fileId are required' });
    }
    await assertUserOwnsDevice(req.session.userId, deviceId);
    const cacheCol = await col('file_metadata_cache');
    const doc = await cacheCol.findOne({
      id: `${deviceId}:${volumeKey}:${fileId}`,
      user_id: req.session.userId,
    });
    if (!doc || !doc.filebase_object_key) {
      return res.status(404).json({ error: 'File is not currently cached in Filebase' });
    }
    const downloadUrl = await fb.presignDownload({ objectKey: doc.filebase_object_key, expiresSec: 900 });
    await cacheCol.updateOne(
      { id: doc.id },
      { $set: { filebase_last_accessed_at: new Date() } }
    );
    return res.json({ downloadUrl, objectKey: doc.filebase_object_key, size: Number(doc.filebase_size || doc.size || 0) });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to get Filebase download URL' });
  }
});

// Manually evict a cached object or cancel a pending Filebase pin
router.delete('/filebase/cached/:deviceId/:volumeKey/:fileId', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const { deviceId, volumeKey, fileId } = req.params;
    await assertUserOwnsDevice(req.authUserId, deviceId);
    const cacheCol = await col('file_metadata_cache');
    const doc = await cacheCol.findOne({
      id: `${deviceId}:${volumeKey}:${fileId}`,
      user_id: req.authUserId,
    });
    if (!doc) {
      return res.status(404).json({ error: 'Cached file record not found' });
    }
    if (doc.filebase_object_key) {
      const fb = new FilebaseStorageProvider();
      if (fb.isConfigured()) {
        await fb.deleteObject(doc.filebase_object_key);
      }
    }
    await cacheCol.updateOne(
      { id: doc.id },
      {
        $unset: {
          filebase_object_key: '',
          filebase_size: '',
          filebase_last_accessed_at: '',
          filebase_pin_requested: '',
          filebase_pin_requested_at: '',
        },
        $set: { storage_backend: doc.b2_head_key ? 'hybrid' : 'agent' },
      }
    );
    return res.json({ ok: true });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to evict Filebase object' });
  }
});

// Manual cleanup trigger (also invoked on periodic interval)
router.post('/cleanup', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const result = await runDeliveryCleanup();
    let purgedFailed = 0;
    if (req.body?.purgeFailed) {
      const jobsCol = await col('delivery_jobs');
      const cacheCol = await col('file_metadata_cache');
      const staleStatuses = ['FAILED_PERMANENT', 'FAILED_RETRYABLE', 'WAITING_FOR_STORAGE', 'UPLOADING_TO_STAGING', 'EXPIRED'];
      const staleJobs = await jobsCol
        .find({ user_id: req.authUserId, status: { $in: staleStatuses } })
        .toArray();
      for (const job of staleJobs) {
        const provider = getProvider(job.provider);
        if (provider && job.object_key) {
          await provider.deleteObject(job.object_key).catch(() => {});
        }
        if (job.file_id) {
          await cacheCol.deleteOne({
            id: `${job.dest_device_id}:${job.volume_key}:${job.file_id}`,
            storage_backend: 'staged',
          });
        }
        await jobsCol.deleteOne({ id: job.id });
        purgedFailed += 1;
      }
    }
    return res.json({ ok: true, ...result, purgedFailed });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Cleanup failed' });
  }
});

export default router;
