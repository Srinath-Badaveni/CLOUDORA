import crypto from 'crypto';
import { Router } from 'express';
import { config } from '../config.js';
import { col } from '../db/mongo.js';
import { requireAuth, requireAuthOrAgentDevice } from '../middleware/auth.js';
import { runDeliveryCleanup } from '../services/deliveryCleanup.js';
import { redisCoordinator } from '../services/redisCoordinator.js';
import { BackblazeB2EmergencyProvider } from '../services/storage/BackblazeB2EmergencyProvider.js';
import { DbbyteStorageProvider } from '../services/storage/DbbyteStorageProvider.js';
import { FilebaseStorageProvider } from '../services/storage/FilebaseStorageProvider.js';
import {
  evictOldestFilebaseObjects,
  evictOldestS3CacheObjects,
  getEnabledProviderForUser,
  getProviderInstanceForUser,
  getStagingUsageSummary,
  getUserProviderControlMap,
  getZeroRenderOnlineUploads,
  selectStagingProvider,
  setPrimaryStagingProvider,
  setZeroRenderOnlineUploads,
} from '../services/storage/StorageProviderRouter.js';
import {
  deleteDriveFile,
  getUserDrivePoolStats,
  initiateDriveResumableUpload,
  mintDriveDownloadTicket,
} from '../services/storage/GoogleDrivePoolProvider.js';
import { recordActivityEvent } from '../services/intelligence/activityService.js';
import { TigrisStorageProvider } from '../services/storage/TigrisStorageProvider.js';
import {
  extractDateBuckets,
  inferMediaKind,
  invalidateUserPhotoCaches,
  sanitizeCaptureDate,
} from '../services/photosService.js';
import { logAudit } from '../utils/audit.js';
import { recordFlowLog } from '../services/flowLogger.js';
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

function renderProxyUploadDenied(req) {
  const sizeBytes = Number(req.headers['content-length'] || 0);
  return (
    config.maxRenderFileRelayBytes === 0 ||
    !Number.isSafeInteger(sizeBytes) ||
    sizeBytes <= 0 ||
    sizeBytes > config.maxRenderFileRelayBytes
  );
}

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

function getDeliveryProviderRole(job) {
  if (job.provider_role) return job.provider_role;
  if (job.pinned_important) return 'important_only';
  return job.provider === 'b2_emergency' ? 'emergency' : 'staging';
}

async function isDeliveryProviderRoleActive(userId, job) {
  const requiredRole = getDeliveryProviderRole(job);
  if (job.provider === 'gdrive') {
    const pool = await getUserDrivePoolStats(userId);
    return pool.accounts.some(
      (account) =>
        account.id === job.drive_account_id &&
        account.enabled &&
        account.status !== 'reauth_required' &&
        account.mode === requiredRole
    );
  }
  return Boolean(await getEnabledProviderForUser(userId, job.provider, [requiredRole]));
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
router.get('/usage', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const summary = await getStagingUsageSummary(req.authUserId);
    return res.json({
      ...summary,
      routing: {
        ...summary.routing,
        zeroRenderOnlineUploads: config.maxRenderFileRelayBytes === 0
          ? true
          : summary.routing?.zeroRenderOnlineUploads ?? true,
        renderRelayDisabled: config.maxRenderFileRelayBytes === 0,
      },
      redis: redisCoordinator.status(),
      retentionDays: config.staging.retentionDays,
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to read provider usage' });
  }
});

// Switch Primary Tier 1 staging provider and/or toggle zero-Render online upload routing
router.post('/routing/primary', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const { primaryProvider, zeroRenderOnlineUploads } = req.body || {};
    if (zeroRenderOnlineUploads === false && config.maxRenderFileRelayBytes === 0) {
      return res.status(409).json({
        error: 'Render file relay is disabled for this deployment.',
        code: 'DIRECT_TRANSFER_REQUIRED',
      });
    }
    let active = null;
    if (primaryProvider !== undefined) {
      if (!['gdrive', 'tigris', 'dbbyte', 'filebase'].includes(String(primaryProvider))) {
        return res.status(400).json({ error: 'primaryProvider must be "gdrive", "tigris", "dbbyte", or "filebase"' });
      }
      active = await setPrimaryStagingProvider(primaryProvider);
    }
    if (zeroRenderOnlineUploads !== undefined) {
      await setZeroRenderOnlineUploads(Boolean(zeroRenderOnlineUploads));
    }
    const summary = await getStagingUsageSummary(req.authUserId);
    return res.json({
      ok: true,
      primaryProvider: active || summary.routing?.primaryProvider || 'tigris',
      zeroRenderOnlineUploads: summary.routing?.zeroRenderOnlineUploads ?? true,
      routing: summary.routing,
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to update routing settings' });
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
    const fifteenMinAgo = new Date(Date.now() - 15 * 60 * 1000);
    await jobsCol.updateMany(
      {
        user_id: req.authUserId,
        dest_device_id: deviceId,
        status: 'DELIVERING',
        updated_at: { $lt: fifteenMinAgo },
      },
      {
        $set: {
          status: 'AGENT_CONNECTED',
          updated_at: new Date(),
        },
      }
    );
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
function resolveRequestOrigin(req) {
  const directOrigin = String(req.headers.origin || '').trim();
  if (directOrigin) return directOrigin;
  const referer = String(req.headers.referer || '').trim();
  if (!referer) return '';
  try {
    return new URL(referer).origin;
  } catch {
    return '';
  }
}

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
      vaultKeyVersion = 0,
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
      pinnedImportant = false,
      onlineDirectProbe = false,
      takenAt,
      mediaKind,
      isScreenshot = false,
      width,
      height,
      durationMs,
      tzOffsetMinutes,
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
      const terminalStatuses = new Set(['DELIVERED', 'FAILED_PERMANENT', 'EXPIRED']);
      if (
        existing.provider &&
        !terminalStatuses.has(existing.status) &&
        !(await isDeliveryProviderRoleActive(req.session.userId, existing))
      ) {
        await jobsCol.updateOne(
          { id: existing.id },
          {
            $set: {
              status: 'FAILED_PERMANENT',
              last_error: 'The assigned storage provider role changed; create a new delivery upload.',
              updated_at: new Date(),
            },
          }
        );
        existing.status = 'FAILED_PERMANENT';
      }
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

            const prov =
              existing.provider !== 'gdrive'
                ? await getEnabledProviderForUser(req.session.userId, existing.provider, [
                    getDeliveryProviderRole(existing),
                  ])
                : null;
            if (prov && prov.isConfigured()) {
              retryUploadUrl = await prov.presignUpload({
                objectKey: existing.object_key,
                expiresSec: 1800,
                contentLength: Number(encryptedSize || 0),
              });
            }
          }
          if (
            (existing.status === 'UPLOADING_TO_STAGING' || existing.status === 'WAITING_UPLOAD') &&
            !retryUploadUrl
          ) {
            await jobsCol.deleteOne({ id: existing.id });
          } else {
            return res.status(200).json({
              deduplicated: true,
              job: latestJob,
              ...(retryUploadUrl ? { uploadUrl: retryUploadUrl, provider: existing.provider } : {}),
            });
          }
        }
      }
    }

    const destOnline = isDeviceConnected(String(destDeviceId));
    if (onlineDirectProbe && destOnline && !(await getZeroRenderOnlineUploads())) {
      return res.status(200).json({
        waiting: true,
        fallbackToRelay: true,
        reason: 'Online uploads restricted to direct Agent relay (Zero-Render Cloud disabled)',
      });
    }
    const selection = await selectStagingProvider({
      userId: req.session.userId,
      encryptedSize: Number(encryptedSize),
      destOnline,
      allowEmergencyFallback: Boolean(allowEmergencyFallback),
      purpose: pinnedImportant ? 'important' : 'staging',
    });
    if (selection.ok && selection.providerName && selection.providerName !== 'gdrive') {
      const controls = await getUserProviderControlMap(req.session.userId);
      const selMode = controls[selection.providerName]?.mode;
      if (selection.providerName === 'filebase' || selMode === 'lru_cache' || selMode === 'important_only') {
        await evictOldestS3CacheObjects(req.session.userId, selection.providerName, Number(encryptedSize || 0));
      }
    }

    const jobId = crypto.randomUUID();
    const now = new Date();
    const expiresAt = new Date(now.getTime() + config.staging.retentionDays * 24 * 60 * 60 * 1000);

    if (!selection.ok) {
      if (onlineDirectProbe && destOnline) {
        return res.status(200).json({
          waiting: true,
          fallbackToRelay: true,
          reason: selection.reason,
          exceedsFreeAllowance: Boolean(selection.exceedsFreeAllowance),
        });
      }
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
    let driveAccountId = '';
    let driveAccessToken = '';
    let driveFileId = '';

    if (selection.providerName === 'gdrive' && selection.driveAccount) {
      const gSession = await initiateDriveResumableUpload({
        accountDoc: selection.driveAccount._doc,
        fileName: `${String(fileId).replace(/[^a-zA-Z0-9_-]/g, '')}.clde3`,
        sizeBytes: Number(encryptedSize || 0),
        origin: resolveRequestOrigin(req),
      });
      uploadUrl = gSession.sessionUri;
      driveAccountId = gSession.accountId;
      driveAccessToken = gSession.accessToken;
      driveFileId = gSession.driveFileId;
    } else if (
      Number(multipartParts) > 1 &&
      typeof selection.provider?.initMultipart === 'function' &&
      typeof selection.provider?.presignPart === 'function'
    ) {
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
      provider_role:
        selection.providerName === 'b2_emergency'
          ? 'emergency'
          : pinnedImportant
          ? 'important_only'
          : 'staging',
      object_key: objectKey,
      ...(driveAccountId ? { drive_account_id: driveAccountId } : {}),
      ...(driveFileId ? { drive_file_id: driveFileId } : {}),
      pinned_important: Boolean(pinnedImportant),
      multipart_upload_id: multipartUploadId,
      multipart_part_count: partUrls.length || 1,
      completed_parts: [],
      encryption_version: String(encryptionVersion),
      key_version: Number(keyVersion || 1),
      ...(vaultKeyVersion ? { vault_key_version: Number(vaultKeyVersion) } : {}),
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
      ...(takenAt ? { taken_at: String(takenAt) } : {}),
      ...(mediaKind ? { media_kind: String(mediaKind) } : {}),
      ...(isScreenshot ? { is_screenshot: true } : {}),
      ...(width ? { width: Number(width) } : {}),
      ...(height ? { height: Number(height) } : {}),
      ...(durationMs !== undefined ? { duration_ms: Number(durationMs) } : {}),
      ...(tzOffsetMinutes !== undefined ? { tz_offset_minutes: Number(tzOffsetMinutes) } : {}),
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
      ...(driveAccountId ? { driveAccountId, accessToken: driveAccessToken, driveFileId } : {}),
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to create delivery job' });
  }
});

// Streaming encrypted proxy upload fallback when browser CORS blocks direct PUT (e.g. Filebase OPTIONS 403)
router.put('/jobs/:id/proxy-upload', requireAuth, async (req, res) => {
  if (renderProxyUploadDenied(req)) {
    return res.status(409).json({
      error: 'Proxy uploads through the application server are disabled. Upload directly to the configured cloud provider.',
      code: 'DIRECT_TRANSFER_REQUIRED',
    });
  }
  try {
    const jobsCol = await col('delivery_jobs');
    const job = await jobsCol.findOne({ id: req.params.id, user_id: req.session.userId });
    if (!job) return res.status(404).json({ error: 'Delivery job not found' });
    if (!job.provider || !job.object_key) {
      return res.status(400).json({ error: 'Delivery job has no staging target' });
    }
    if (!(await isDeliveryProviderRoleActive(req.session.userId, job))) {
      return res.status(503).json({ error: 'The delivery provider is disabled or no longer assigned its required role' });
    }
    const provider = await getEnabledProviderForUser(req.session.userId, job.provider, [
      getDeliveryProviderRole(job),
    ]);
    if (!provider || !provider.isConfigured()) {
      return res.status(503).json({ error: `${job.provider} is disabled or not configured` });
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
    if (!(await isDeliveryProviderRoleActive(req.session.userId, job))) {
      return res.status(503).json({ error: 'The delivery provider is disabled or no longer assigned its required role' });
    }
    const provider = await getEnabledProviderForUser(req.session.userId, job.provider, [
      getDeliveryProviderRole(job),
    ]);
    if (!provider) return res.status(503).json({ error: 'Provider disabled or unavailable' });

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

// Idempotently record a completed S3/Tigris/B2 multipart part ETag for resumable staging
router.post('/jobs/:id/multipart-part-ack', requireAuth, async (req, res) => {
  try {
    const partNumber = Number(req.body?.partNumber || 0);
    const etag = String(req.body?.etag || '').trim();
    if (!Number.isInteger(partNumber) || partNumber < 1 || !etag) {
      return res.status(400).json({ error: 'partNumber (>=1) and etag are required' });
    }
    const jobsCol = await col('delivery_jobs');
    const job = await jobsCol.findOne({ id: req.params.id, user_id: req.session.userId });
    if (!job) return res.status(404).json({ error: 'Delivery job not found' });

    const existingParts = Array.isArray(job.completed_parts) ? job.completed_parts : [];
    const filtered = existingParts.filter((p) => Number(p.partNumber) !== partNumber);
    filtered.push({ partNumber, etag });
    filtered.sort((a, b) => Number(a.partNumber) - Number(b.partNumber));

    await jobsCol.updateOne(
      { id: job.id },
      { $set: { completed_parts: filtered, updated_at: new Date() } }
    );
    return res.json({ ok: true, completedParts: filtered });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to acknowledge part' });
  }
});

// Query authoritative server-side staging resume state & refresh presigned part URLs
router.get('/jobs/:id/resume-state', requireAuth, async (req, res) => {
  try {
    const jobsCol = await col('delivery_jobs');
    const job = await jobsCol.findOne({ id: req.params.id, user_id: req.session.userId });
    if (!job) return res.status(404).json({ error: 'Delivery job not found' });

    let partUrls = [];
    const completedParts = Array.isArray(job.completed_parts) ? job.completed_parts : [];
    const completedSet = new Set(completedParts.map((p) => Number(p.partNumber)));
    if (job.multipart_upload_id && job.provider && job.provider !== 'gdrive' && job.object_key) {
      const provider = await getEnabledProviderForUser(req.session.userId, job.provider, [
        getDeliveryProviderRole(job),
      ]);
      if (provider && typeof provider.presignPart === 'function') {
        const totalParts = Math.min(1000, Math.max(1, Number(job.multipart_part_count || 1)));
        for (let p = 1; p <= totalParts; p += 1) {
          if (completedSet.has(p)) continue;
          const pUrl = await provider.presignPart({
            objectKey: job.object_key,
            uploadId: job.multipart_upload_id,
            partNumber: p,
            expiresSec: 1800,
          });
          partUrls.push({ partNumber: p, uploadUrl: pUrl });
        }
      }
    }
    return res.json({
      ok: true,
      jobId: job.id,
      status: job.status,
      provider: job.provider,
      objectKey: job.object_key || '',
      multipartUploadId: job.multipart_upload_id || '',
      multipartPartCount: Number(job.multipart_part_count || 1),
      completedParts,
      partUrls,
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load resume state' });
  }
});

// Mark encrypted staging upload complete and notify destination Agent if online
router.post('/jobs/:id/staged', requireAuth, async (req, res) => {
  try {
    const jobsCol = await col('delivery_jobs');
    const job = await jobsCol.findOne({ id: req.params.id, user_id: req.session.userId });
    if (!job) return res.status(404).json({ error: 'Delivery job not found' });
    if (!(await isDeliveryProviderRoleActive(req.session.userId, job))) {
      return res.status(503).json({ error: 'The delivery provider is disabled or no longer assigned its required role' });
    }
    if (!canTransition(job.status, 'WAITING_FOR_AGENT')) {
      return res.status(409).json({ error: `Invalid transition from ${job.status}` });
    }

    const driveFileId = String(req.body?.driveFileId || job.drive_file_id || '').trim();
    const destOnline = isDeviceConnected(job.dest_device_id);
    const nextStatus = destOnline ? 'AGENT_CONNECTED' : 'WAITING_FOR_AGENT';
    const now = new Date();
    await jobsCol.updateOne(
      { id: job.id },
      {
        $set: {
          status: nextStatus,
          ...(driveFileId ? { drive_file_id: driveFileId } : {}),
          staged_at: now,
          updated_at: now,
        },
      }
    );

    if (job.file_id && job.encrypted_meta) {
      let drivePersistentInCache = false;
      let s3PersistentInCache = false;
      if (job.provider === 'gdrive' && job.drive_account_id && driveFileId) {
        const drivesCol = await col('google_drive_accounts');
        const gAcc = await drivesCol.findOne({ id: job.drive_account_id, user_id: req.session.userId });
        drivePersistentInCache = Boolean(
          job.pinned_important || gAcc?.mode === 'lru_cache' || gAcc?.mode === 'important_only'
        );
      } else if (job.provider && job.provider !== 'gdrive' && job.object_key) {
        const controls = await getUserProviderControlMap(req.session.userId);
        const s3Ctrl = controls[job.provider];
        s3PersistentInCache = Boolean(
          job.pinned_important || s3Ctrl?.mode === 'lru_cache' || s3Ctrl?.mode === 'important_only'
        );
      }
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
            ...(job.pinned_important ? { pinned_important: true } : {}),
            ...(drivePersistentInCache || s3PersistentInCache ? { storage_backend: 'hybrid' } : {}),
            ...(s3PersistentInCache
              ? {
                  cloud_cache_provider: job.provider,
                  cloud_cache_key: job.object_key,
                  cloud_cache_size: Number(job.encrypted_size || 0),
                  cloud_cache_last_accessed_at: now,
                  ...(job.provider === 'filebase'
                    ? {
                        filebase_object_key: job.object_key,
                        filebase_size: Number(job.encrypted_size || 0),
                        filebase_last_accessed_at: now,
                      }
                    : {}),
                }
              : {}),
            ...(drivePersistentInCache
              ? {
                  drive_account_id: job.drive_account_id,
                  drive_file_id: driveFileId,
                  drive_size: Number(job.encrypted_size || 0),
                  drive_last_accessed_at: now,
                }
              : {}),
            stream_header: job.stream_header || '',
            encrypted_meta: job.encrypted_meta,
            cached_at: now,
            uploaded_at: now,
            ...(() => {
              const taken = sanitizeCaptureDate(job.taken_at || now, now);
              const buckets = extractDateBuckets(taken, job.tz_offset_minutes);
              return {
                taken_at: taken,
                capture_year: buckets.year,
                capture_month: buckets.month,
                capture_day: buckets.day,
                media_kind: inferMediaKind({
                  media_kind: job.media_kind,
                  vault_id: job.vault_id,
                  mime_category: job.mime_category,
                }),
                ...(job.is_screenshot ? { is_screenshot: true } : {}),
                ...(job.width ? { width: Number(job.width) } : {}),
                ...(job.height ? { height: Number(job.height) } : {}),
                ...(job.duration_ms !== undefined ? { duration_ms: Number(job.duration_ms) } : {}),
              };
            })(),
          },
          $setOnInsert: {
            id: `${job.dest_device_id}:${job.volume_key}:${job.file_id}`,
            user_id: req.session.userId,
            device_id: job.dest_device_id,
            volume_key: job.volume_key,
            entry_id: job.file_id,
            parent_id: job.parent_id || 'root',
            relative_path: '',
            ...(!drivePersistentInCache && !s3PersistentInCache ? { storage_backend: 'staged' } : {}),
            on_agent: false,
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
      await invalidateUserPhotoCaches(req.session.userId);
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

// Issue short-lived presigned download URL (or direct Google Drive ticket) for destination Agent
router.post('/jobs/:id/download-url', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const jobsCol = await col('delivery_jobs');
    const query = { id: req.params.id, user_id: req.authUserId };
    if (req.authDeviceId) query.dest_device_id = req.authDeviceId;
    const job = await jobsCol.findOne(query);
    if (!job) return res.status(404).json({ error: 'Delivery job not found' });
    if (!(await isDeliveryProviderRoleActive(req.authUserId, job))) {
      return res.status(503).json({ error: 'The delivery provider is disabled or no longer assigned its required role' });
    }

    let downloadUrl = '';
    let driveAccessToken = '';
    if (job.provider === 'gdrive' && job.drive_account_id && job.drive_file_id) {
      const drivesCol = await col('google_drive_accounts');
      const acc = await drivesCol.findOne({ id: job.drive_account_id, user_id: req.authUserId });
      if (!acc) return res.status(503).json({ error: 'Google Drive account unavailable' });
      const ticket = await mintDriveDownloadTicket(acc, job.drive_file_id);
      const supportsBearer = String(req.headers['x-supports-bearer'] || '') === '1';
      if (supportsBearer) {
        downloadUrl = ticket.downloadUrl;
        driveAccessToken = ticket.accessToken;
      } else {
        if (config.maxRenderFileRelayBytes === 0) {
          return res.status(409).json({
            error: 'This agent version must support direct Google Drive downloads to avoid Render file relay.',
            code: 'DIRECT_TRANSFER_REQUIRED',
          });
        }
        // Legacy Agent APK fallback (< v1.0.79 without Authorization: Bearer header support)
        const exp = Date.now() + 15 * 60 * 1000;
        const payload = Buffer.from(JSON.stringify({ jobId: job.id, userId: req.authUserId, exp })).toString('base64url');
        const sig = crypto
          .createHmac('sha256', config.sessionSecret || 'cloudora-drive-proxy')
          .update(payload)
          .digest('base64url');
        const hostBase = req.headers.host ? `${req.protocol}://${req.headers.host}` : '';
        downloadUrl = `${hostBase}/api/delivery/jobs/${encodeURIComponent(job.id)}/drive-proxy?token=${encodeURIComponent(`${payload}.${sig}`)}`;
      }
    } else {
      const provider = (await getProviderInstanceForUser(req.authUserId, job.provider)) || getProvider(job.provider);
      if (!provider || !job.object_key) {
        return res.status(503).json({ error: 'Staging provider unavailable' });
      }
      downloadUrl = await provider.presignDownload({ objectKey: job.object_key, expiresSec: 900 });
    }
    await jobsCol.updateOne({ id: job.id }, { $set: { status: 'DELIVERING', updated_at: new Date() } });
    recordFlowLog({
      userId: req.authUserId,
      direction: 'cloud_to_agent',
      stage: 'delivery_download',
      provider: job.provider || 'staging',
      accountLabel: job.provider === 'gdrive' ? String(job.drive_account_id || 'Google Drive') : String(job.provider || ''),
      role: 'delivery',
      deviceId: job.dest_device_id || '',
      fileId: job.file_id || '',
      sizeBytes: Number(job.encrypted_size || job.plain_size || 0),
      status: 'ok',
      detail: `Agent fetching staged job ${job.id}`,
    }).catch(() => {});

    return res.json({
      downloadUrl,
      ...(driveAccessToken ? { accessToken: driveAccessToken, driveFileId: job.drive_file_id, driveAccountId: job.drive_account_id } : {}),
      provider: job.provider,
      isBundle: Boolean(job.is_bundle),
      bundleItems: job.bundle_items || [],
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

// Fallback stream for legacy Agent APKs without Authorization header support on Google Drive URLs
router.get('/jobs/:id/drive-proxy', async (req, res) => {
  if (config.maxRenderFileRelayBytes === 0) {
    return res.status(409).json({
      error: 'Google Drive downloads through the application server are disabled.',
      code: 'DIRECT_TRANSFER_REQUIRED',
    });
  }
  try {
    const token = String(req.query.token || '');
    const parts = token.split('.');
    if (parts.length !== 2) return res.status(401).json({ error: 'Invalid proxy token' });
    const [payload, sig] = parts;
    const expectedSig = crypto
      .createHmac('sha256', config.sessionSecret || 'cloudora-drive-proxy')
      .update(payload)
      .digest('base64url');
    if (sig.length !== expectedSig.length || !crypto.timingSafeEqual(Buffer.from(sig), Buffer.from(expectedSig))) {
      return res.status(401).json({ error: 'Invalid proxy token signature' });
    }
    const parsed = JSON.parse(Buffer.from(payload, 'base64url').toString('utf8'));
    if (parsed.jobId !== req.params.id || Date.now() > Number(parsed.exp || 0)) {
      return res.status(401).json({ error: 'Expired proxy token' });
    }

    const jobsCol = await col('delivery_jobs');
    const job = await jobsCol.findOne({ id: req.params.id, user_id: parsed.userId });
    if (!job || job.provider !== 'gdrive' || !job.drive_account_id || !job.drive_file_id) {
      return res.status(404).json({ error: 'Google Drive delivery job not found' });
    }
    const relaySize = Number(job.encrypted_size || job.total_size || 0);
    if (!Number.isSafeInteger(relaySize) || relaySize <= 0 || relaySize > config.maxRenderFileRelayBytes) {
      return res.status(409).json({
        error: 'Google Drive download exceeds the configured Render relay limit.',
        code: 'DIRECT_TRANSFER_REQUIRED',
      });
    }
    if (!(await isDeliveryProviderRoleActive(parsed.userId, job))) {
      return res.status(503).json({ error: 'The Google Drive account is disabled or no longer assigned its required role' });
    }
    const drivesCol = await col('google_drive_accounts');
    const acc = await drivesCol.findOne({ id: job.drive_account_id, user_id: parsed.userId });
    if (!acc) return res.status(503).json({ error: 'Google Drive account unavailable' });

    const ticket = await mintDriveDownloadTicket(acc, job.drive_file_id);
    const rangeHeader = String(req.headers.range || '');
    const upstream = await fetch(ticket.downloadUrl, {
      headers: {
        Authorization: `Bearer ${ticket.accessToken}`,
        ...(rangeHeader ? { Range: rangeHeader } : {}),
      },
    });
    if (rangeHeader && upstream.status !== 206) {
      await upstream.body?.cancel();
      if (upstream.status === 416) {
        const contentRange = upstream.headers.get('content-range');
        if (contentRange) res.setHeader('Content-Range', contentRange);
        return res.status(416).end();
      }
      if (upstream.ok) {
        return res.status(502).json({ error: 'Google Drive ignored the requested byte range' });
      }
    }
    if (!upstream.ok || !upstream.body) {
      return res.status(upstream.status || 502).json({ error: `Google Drive fetch failed (${upstream.status})` });
    }
    res.status(upstream.status);
    res.setHeader('Content-Type', 'application/octet-stream');
    const cl = upstream.headers.get('content-length');
    if (cl) res.setHeader('Content-Length', cl);
    const cr = upstream.headers.get('content-range');
    if (cr) res.setHeader('Content-Range', cr);
    if (rangeHeader) res.setHeader('Accept-Ranges', 'bytes');
    const { Readable } = await import('stream');
    Readable.fromWeb(upstream.body).pipe(res);
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Drive proxy download failed' });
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
    let stagingCleaned = false;
    let keptInDriveCache = false;
    const driveFileId = String(job.drive_file_id || '');

    let keptInS3Cache = false;
    let keptS3Provider = '';
    if (job.provider === 'gdrive' && job.drive_account_id && driveFileId) {
      const drivesCol = await col('google_drive_accounts');
      const acc = await drivesCol.findOne({ id: job.drive_account_id, user_id: req.authUserId });
      const keepInCache =
        getDeliveryProviderRole(job) === 'important_only' &&
        acc?.enabled !== false &&
        acc?.mode === 'important_only';
      if (keepInCache && acc) {
        keptInDriveCache = true;
      } else if (immediateCleanup && acc) {
        stagingCleaned = await deleteDriveFile(acc, driveFileId);
      }
    } else {
      const controls = await getUserProviderControlMap(req.authUserId);
      const ctrl = controls[job.provider];
      const keepInS3 = Boolean(
        job.object_key &&
          getDeliveryProviderRole(job) === 'important_only' &&
          ctrl?.mode === 'important_only' &&
          ctrl?.enabled &&
          !ctrl?.disconnected
      );
      const shouldClean = !keepInS3 && immediateCleanup && (ctrl?.autoDeleteAfterAck ?? true);
      const provider = (await getProviderInstanceForUser(req.authUserId, job.provider)) || getProvider(job.provider);
      if (keepInS3 || (!shouldClean && job.object_key)) {
        keptInS3Cache = true;
        keptS3Provider = job.provider;
      } else if (shouldClean && provider && job.object_key) {
        stagingCleaned = await provider.deleteObject(job.object_key);
      }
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
            storage_backend:
              keptInDriveCache ||
              keptInS3Cache ||
              existingCache?.video_cache_file_id ||
              existingCache?.video_cache_key ||
              existingCache?.drive_head_id ||
              existingCache?.b2_head_key
                ? 'hybrid'
                : 'agent',
            on_agent: true,
            ...(keptInS3Cache
              ? {
                  cloud_cache_provider: keptS3Provider,
                  cloud_cache_key: job.object_key,
                  cloud_cache_role: getDeliveryProviderRole(job),
                  cloud_cache_size: Number(job.encrypted_size || 0),
                  cloud_cache_last_accessed_at: now,
                  ...(keptS3Provider === 'filebase'
                    ? {
                        filebase_object_key: job.object_key,
                        filebase_size: Number(job.encrypted_size || 0),
                        filebase_last_accessed_at: now,
                      }
                    : {}),
                }
              : {}),
            ...(keptInDriveCache
              ? {
                  drive_account_id: job.drive_account_id,
                  drive_file_id: driveFileId,
                  cloud_cache_role: getDeliveryProviderRole(job),
                  drive_size: Number(job.encrypted_size || 0),
                  drive_last_accessed_at: now,
                }
              : {}),
            ...(job.pinned_important ? { pinned_important: true } : {}),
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
            ...(job.vault_key_version ? { vault_key_version: Number(job.vault_key_version) } : {}),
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
          ...(!keptInDriveCache
            ? {
                $unset: {
                  drive_account_id: '',
                  drive_file_id: '',
                  drive_size: '',
                  drive_last_accessed_at: '',
                },
              }
            : {}),
        },
        { upsert: true }
      );
      await invalidateUserPhotoCaches(req.authUserId || req.session?.userId);
    }

    await logAudit({
      userId: req.authUserId,
      deviceId: job.dest_device_id,
      eventType: 'DELIVERY_JOB_ACKED',
      ipAddress: req.ip,
      details: { jobId: job.id, provider: job.provider, stagingCleaned },
    });

    recordActivityEvent({
      userId: req.authUserId,
      category: 'backup',
      action: 'delivery_completed',
      deviceId: job.dest_device_id,
      provider: job.provider,
      sizeBytes: Number(job.plain_size || job.encrypted_size || 0),
      itemCount: 1,
      status: 'ok',
      backupStatus: 'backed_up',
    }).catch(() => {});

    return res.json({ ok: true, status: 'DELIVERED', stagingCleaned });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to acknowledge delivery' });
  }
});

// Report recoverable or permanent delivery failure (callable by Web/Client OR Agent device)
router.post('/jobs/:id/fail', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const { error = 'Delivery failed', permanent = false } = req.body || {};
    const jobsCol = await col('delivery_jobs');
    const query = { id: req.params.id, user_id: req.authUserId };
    if (req.authDeviceId) query.dest_device_id = req.authDeviceId;
    const job = await jobsCol.findOne(query);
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
    recordFlowLog({
      userId: req.authUserId,
      direction: 'cloud_to_agent',
      stage: 'delivery_download',
      provider: job.provider || 'staging',
      accountLabel: job.provider === 'gdrive' ? String(job.drive_account_id || 'Google Drive') : String(job.provider || ''),
      role: 'delivery',
      deviceId: job.dest_device_id || '',
      fileId: job.file_id || '',
      sizeBytes: Number(job.encrypted_size || job.plain_size || 0),
      status: 'failed',
      detail: errStr,
    }).catch(() => {});
    recordActivityEvent({
      userId: req.authUserId,
      category: 'backup',
      action: nextStatus === 'FAILED_PERMANENT' ? 'delivery_failed_permanent' : 'delivery_retry',
      deviceId: job.dest_device_id || '',
      provider: job.provider || 'staging',
      sizeBytes: Number(job.plain_size || job.encrypted_size || 0),
      itemCount: 1,
      status: 'failed',
      backupStatus: 'failed',
    }).catch(() => {});
    return res.json({ ok: true, status: nextStatus, retryCount: retries });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to record failure' });
  }
});

// Long-term Filebase LRU cache endpoints (optional & zero-knowledge)
router.post('/filebase/cache-init', requireAuth, async (req, res) => {
  try {
    const fb = await getEnabledProviderForUser(req.session.userId, 'filebase', ['lru_cache']);
    if (!fb) {
      return res.status(503).json({ error: 'Filebase is disabled or not configured', code: 'FILEBASE_NOT_CONFIGURED' });
    }
    const { deviceId, volumeKey = 'internal', fileId, encryptedSize = 0 } = req.body || {};
    if (!deviceId || !fileId) {
      return res.status(400).json({ error: 'deviceId and fileId are required' });
    }
    await assertUserOwnsDevice(req.session.userId, deviceId);
    const controls = await getUserProviderControlMap(req.session.userId);
    const fbQuota = Number(controls.filebase?.budgetBytes || config.filebase.maxQuotaBytes);
    const incoming = Math.max(0, Number(encryptedSize) || 0);
    if (incoming > fbQuota) {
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
  if (renderProxyUploadDenied(req)) {
    return res.status(409).json({
      error: 'Proxy uploads through the application server are disabled. Upload directly to the configured cloud provider.',
      code: 'DIRECT_TRANSFER_REQUIRED',
    });
  }
  try {
    const fb = await getEnabledProviderForUser(req.session.userId, 'filebase', ['lru_cache']);
    if (!fb) {
      return res.status(503).json({ error: 'Filebase is disabled or not configured', code: 'FILEBASE_NOT_CONFIGURED' });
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
    if (!(await getEnabledProviderForUser(req.session.userId, 'filebase', ['lru_cache']))) {
      return res.status(503).json({ error: 'Filebase is disabled or not assigned the LRU cache role', code: 'FILEBASE_NOT_CONFIGURED' });
    }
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
    if (!(await getEnabledProviderForUser(req.authUserId, 'filebase', ['lru_cache']))) {
      return res.json({
        available: false,
        reason: 'FILEBASE_NOT_CONFIGURED',
        items: [],
      });
    }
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
      available: true,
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
    if (pinned && !(await getEnabledProviderForUser(req.session.userId, 'filebase', ['lru_cache']))) {
      return res.status(503).json({ error: 'Filebase is disabled or not assigned the LRU cache role', code: 'FILEBASE_NOT_CONFIGURED' });
    }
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
    if (!(await getEnabledProviderForUser(req.authUserId, 'filebase', ['lru_cache']))) {
      return res.status(503).json({ error: 'Filebase is disabled or not assigned the LRU cache role', code: 'FILEBASE_NOT_CONFIGURED' });
    }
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
    const fb = await getEnabledProviderForUser(req.session.userId, 'filebase', ['lru_cache']);
    if (!fb) {
      return res.status(503).json({ error: 'Filebase is disabled or not configured', code: 'FILEBASE_NOT_CONFIGURED' });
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
      const fb = (await getProviderInstanceForUser(req.authUserId, 'filebase')) || new FilebaseStorageProvider();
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

// Initiate a single packed .cldp bundle delivery covering up to 500 small E2EE files (1L-file scale)
router.post('/jobs/initiate-batch', requireAuth, async (req, res) => {
  try {
    const {
      destDeviceId,
      volumeKey = 'internal',
      packId,
      totalEncryptedSize = 0,
      items = [],
      pinnedImportant = false,
      allowEmergencyFallback = false,
      onlineDirectProbe = false,
    } = req.body || {};

    if (!destDeviceId || !Array.isArray(items) || items.length === 0) {
      return res.status(400).json({ error: 'destDeviceId and non-empty items array are required' });
    }
    await assertUserOwnsDevice(req.session.userId, destDeviceId);
    const destOnline = isDeviceConnected(String(destDeviceId));
    if (onlineDirectProbe && destOnline && !(await getZeroRenderOnlineUploads())) {
      return res.status(200).json({
        waiting: true,
        fallbackToRelay: true,
        reason: 'Online uploads restricted to direct Agent relay (Zero-Render Cloud disabled)',
      });
    }
    const selection = await selectStagingProvider({
      userId: req.session.userId,
      encryptedSize: Number(totalEncryptedSize || 0),
      destOnline,
      allowEmergencyFallback: Boolean(allowEmergencyFallback),
      purpose: pinnedImportant ? 'important' : 'staging',
    });
    if (!selection.ok) {
      return res.status(202).json({ waiting: true, reason: selection.reason });
    }

    const bundlePackId = String(packId || `pack_${crypto.randomBytes(8).toString('hex')}`);
    const jobId = crypto.randomUUID();
    const now = new Date();
    const expiresAt = new Date(now.getTime() + config.staging.retentionDays * 24 * 60 * 60 * 1000);
    const objectKey = `staging/${req.session.userId}/${jobId}/${bundlePackId}.cldp`;

    let uploadUrl = '';
    let driveAccountId = '';
    let driveAccessToken = '';
    let driveFileId = '';

    if (selection.providerName === 'gdrive' && selection.driveAccount) {
      const gSession = await initiateDriveResumableUpload({
        accountDoc: selection.driveAccount._doc,
        fileName: `${bundlePackId}.cldp`,
        sizeBytes: Number(totalEncryptedSize || 0),
        origin: resolveRequestOrigin(req),
      });
      uploadUrl = gSession.sessionUri;
      driveAccountId = gSession.accountId;
      driveAccessToken = gSession.accessToken;
      driveFileId = gSession.driveFileId;
    } else {
      uploadUrl = await selection.provider.presignUpload({
        objectKey,
        expiresSec: 1800,
        contentLength: Number(totalEncryptedSize || 0),
      });
    }

    const sanitizedItems = items.slice(0, 500).map((it) => ({
      fileId: String(it.fileId || ''),
      parentId: String(it.parentId || 'root'),
      encryptionVersion: String(it.encryptionVersion || 'e2ee-v3'),
      keyVersion: Number(it.keyVersion || 1),
      vaultKeyVersion: Number(it.vaultKeyVersion || it.keyVersion || 1),
      wrappedFek: String(it.wrappedFek || ''),
      keyWrapNonce: String(it.keyWrapNonce || ''),
      vaultId: String(it.vaultId || ''),
      frameSize: Number(it.frameSize || 0),
      integrityHash: String(it.integrityHash || ''),
      streamHeader: String(it.streamHeader || ''),
      encryptedMeta: String(it.encryptedMeta || ''),
      plainSize: Number(it.plainSize || 0),
      encryptedSize: Number(it.encryptedSize || 0),
      offset: Number(it.offset || 0),
      length: Number(it.length || 0),
    }));

    const jobsCol = await col('delivery_jobs');
    const jobDoc = {
      id: jobId,
      user_id: req.session.userId,
      source_device_id: 'web',
      dest_device_id: String(destDeviceId),
      volume_key: String(volumeKey),
      file_id: bundlePackId,
      parent_id: 'root',
      idempotency_key: `${destDeviceId}:${volumeKey}:${bundlePackId}`,
      is_bundle: true,
      pack_id: bundlePackId,
      bundle_items: sanitizedItems,
      provider: selection.providerName,
      provider_role:
        selection.providerName === 'b2_emergency'
          ? 'emergency'
          : pinnedImportant
          ? 'important_only'
          : 'staging',
      object_key: objectKey,
      ...(driveAccountId ? { drive_account_id: driveAccountId } : {}),
      ...(driveFileId ? { drive_file_id: driveFileId } : {}),
      pinned_important: Boolean(pinnedImportant),
      encrypted_size: Number(totalEncryptedSize || 0),
      status: 'UPLOADING_TO_STAGING',
      staging_cleaned: false,
      created_at: now,
      updated_at: now,
      expires_at: expiresAt,
    };
    await jobsCol.insertOne(jobDoc);

    return res.status(201).json({
      job: jobDoc,
      provider: selection.providerName,
      packId: bundlePackId,
      uploadUrl,
      ...(driveAccountId ? { driveAccountId, accessToken: driveAccessToken, driveFileId } : {}),
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to initiate batch bundle' });
  }
});

// Commit packed bundle ACK from Agent in one bulkWrite and clean staging immediately
router.post('/jobs/:id/ack-batch', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const jobsCol = await col('delivery_jobs');
    const query = { id: req.params.id, user_id: req.authUserId };
    if (req.authDeviceId) query.dest_device_id = req.authDeviceId;
    const job = await jobsCol.findOne(query);
    if (!job || !job.is_bundle) return res.status(404).json({ error: 'Bundle delivery job not found' });

    const now = new Date();
    let stagingCleaned = false;
    if (job.provider === 'gdrive' && job.drive_account_id && job.drive_file_id && !job.pinned_important) {
      const drivesCol = await col('google_drive_accounts');
      const acc = await drivesCol.findOne({ id: job.drive_account_id, user_id: req.authUserId });
      if (acc) stagingCleaned = await deleteDriveFile(acc, job.drive_file_id);
    } else {
      const provider = (await getProviderInstanceForUser(req.authUserId, job.provider)) || getProvider(job.provider);
      if (provider && job.object_key) stagingCleaned = await provider.deleteObject(job.object_key);
    }

    await jobsCol.updateOne(
      { id: job.id },
      {
        $set: {
          status: 'DELIVERED',
          delivered_at: now,
          staging_cleaned: stagingCleaned,
          cleaned_at: stagingCleaned ? now : null,
          updated_at: now,
        },
      }
    );

    const cacheCol = await col('file_metadata_cache');
    const ops = [];
    for (const it of job.bundle_items || []) {
      if (!it.fileId || !it.encryptedMeta) continue;
      const ext = it.encryptionVersion === 'e2ee-v2' ? 'clde2' : 'clde3';
      ops.push({
        updateOne: {
          filter: { id: `${job.dest_device_id}:${job.volume_key}:${it.fileId}` },
          update: {
            $set: {
              id: `${job.dest_device_id}:${job.volume_key}:${it.fileId}`,
              user_id: req.authUserId,
              device_id: job.dest_device_id,
              volume_key: job.volume_key,
              entry_id: it.fileId,
              parent_id: it.parentId || 'root',
              relative_path: `.cloudora-vault/${it.fileId}.${ext}`,
              storage_backend: 'agent',
              on_agent: true,
              ...(job.pinned_important ? { pinned_important: true } : {}),
              is_dir: false,
              size: Number(it.encryptedSize || it.plainSize || 0),
              plain_size: Number(it.plainSize || 0),
              modified_at: now,
              encryption_version: it.encryptionVersion || 'e2ee-v3',
              key_version: Number(it.keyVersion || 1),
              vault_key_version: Number(it.vaultKeyVersion || it.keyVersion || 1),
              wrapped_fek: it.wrappedFek || '',
              ...(it.keyWrapNonce ? { key_wrap_nonce: it.keyWrapNonce } : {}),
              ...(it.vaultId ? { vault_id: it.vaultId } : {}),
              ...(it.frameSize ? { frame_size: it.frameSize } : {}),
              ...(it.integrityHash ? { integrity_hash: it.integrityHash } : {}),
              stream_header: it.streamHeader || '',
              encrypted_meta: it.encryptedMeta,
              cached_at: now,
            },
          },
          upsert: true,
        },
      });
    }
    if (ops.length > 0) {
      await cacheCol.bulkWrite(ops, { ordered: false });
      const devicesCol = await col('devices');
      await devicesCol.updateOne({ id: job.dest_device_id }, { $inc: { catalog_version: 1 } });
    }

    return res.json({ ok: true, status: 'DELIVERED', unpacked: ops.length, stagingCleaned });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to acknowledge bundle delivery' });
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
        if (job.provider === 'gdrive' && job.drive_account_id && job.drive_file_id) {
          const drivesCol = await col('google_drive_accounts');
          const acc = await drivesCol.findOne({ id: job.drive_account_id, user_id: req.authUserId });
          if (acc) await deleteDriveFile(acc, job.drive_file_id).catch(() => {});
        } else {
          const provider = (await getProviderInstanceForUser(req.authUserId, job.provider)) || getProvider(job.provider);
          if (provider && job.object_key) {
            await provider.deleteObject(job.object_key).catch(() => {});
          }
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
