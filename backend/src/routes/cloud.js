import crypto from 'crypto';
import { Router } from 'express';
import { config } from '../config.js';
import { col } from '../db/mongo.js';
import { requireAuth, requireAuthOrAgentDevice } from '../middleware/auth.js';
import {
  buildGoogleAuthUrl,
  connectDriveAccountWithTokens,
  deleteDriveFile,
  ensureDriveVaultFolder,
  evictOldestDriveObjects,
  exchangeGoogleAuthCode,
  fetchGoogleUserEmail,
  getUserDrivePoolStats,
  getUserGoogleOAuthApp,
  mintAccessTokenForAccount,
  refreshDriveAccountQuota,
  saveUserGoogleOAuthApp,
} from '../services/storage/GoogleDrivePoolProvider.js';
import {
  getEnabledProviderForUser,
  getProviderInstanceForUser,
  getStagingUsageSummary,
  setPrimaryStagingProvider,
  VALID_PROVIDER_MODES,
} from '../services/storage/StorageProviderRouter.js';
import { recordActivityEvent } from '../services/intelligence/activityService.js';
import { logAudit } from '../utils/audit.js';
import { clearFlowLogs, listFlowLogs } from '../services/flowLogger.js';
import { sealSecret, unsealSecret } from '../utils/secretSeal.js';
import {
  handleGoogleLoginCallback,
  isGoogleLoginState,
  resolveGoogleDriveRedirectUri,
} from './auth.js';

const router = Router();
const VALID_S3_PROVIDERS = new Set(['tigris', 'dbbyte', 'filebase', 'b2_emergency']);

async function maybeAutoSelectGDrivePrimary(mode) {
  if (!['lru_cache', 'staging'].includes(String(mode || 'lru_cache'))) return;
  const usageCol = await col('storage_provider_usage');
  const existing = await usageCol.findOne({ id: 'routing:config' });
  if (!existing?.primary_staging_provider) {
    await setPrimaryStagingProvider('gdrive').catch(() => {});
  }
}

function sanitizeProviderControls(controls = {}) {
  const safe = {};
  for (const [key, val] of Object.entries(controls)) {
    const { credentials, ...rest } = val || {};
    safe[key] = rest;
  }
  return safe;
}

function signOAuthState(payloadObj) {
  const raw = Buffer.from(JSON.stringify(payloadObj), 'utf8').toString('base64url');
  const sig = crypto
    .createHmac('sha256', config.sessionSecret || 'cloudora-oauth-state')
    .update(raw)
    .digest('base64url');
  return `${raw}.${sig}`;
}

function verifyOAuthState(stateToken) {
  const parts = String(stateToken || '').split('.');
  if (parts.length !== 2) throw new Error('Invalid OAuth state');
  const [raw, sig] = parts;
  const expected = crypto
    .createHmac('sha256', config.sessionSecret || 'cloudora-oauth-state')
    .update(raw)
    .digest('base64url');
  if (sig.length !== expected.length || !crypto.timingSafeEqual(Buffer.from(sig), Buffer.from(expected))) {
    throw new Error('OAuth state signature mismatch');
  }
  const parsed = JSON.parse(Buffer.from(raw, 'base64url').toString('utf8'));
  if (!parsed?.userId || (parsed.exp && Date.now() > parsed.exp)) {
    throw new Error('OAuth state expired');
  }
  return parsed;
}

// Unified Cloud Overview (Google Drive Pool + Tigris + DBByte + Filebase + Backblaze B2 controls)
router.get('/overview', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const summary = await getStagingUsageSummary(req.authUserId);
    return res.json({
      ...summary,
      providerControls: sanitizeProviderControls(summary.providerControls),
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load cloud overview' });
  }
});

// Connect or update custom credentials for an S3-compatible provider (or re-enable system env)
router.post('/providers/:provider/connect', requireAuth, async (req, res) => {
  try {
    const provider = String(req.params.provider || '').trim();
    if (!VALID_S3_PROVIDERS.has(provider)) {
      return res.status(400).json({ error: 'Unsupported provider' });
    }
    const {
      useSystemCredentials = false,
      endpoint = '',
      region = '',
      bucket = '',
      accessKeyId = '',
      secretAccessKey = '',
      keyId = '',
      applicationKey = '',
      mode,
      priority,
      budgetBytes,
      autoDeleteAfterAck,
    } = req.body || {};

    const cfgCol = await col('cloud_provider_configs');
    const id = `${req.session.userId}:${provider}`;
    const existing = await cfgCol.findOne({ id });
    const now = new Date();

    const updateSet = {
      id,
      user_id: req.session.userId,
      provider,
      enabled: true,
      disconnected: false,
      updated_at: now,
    };

    if (!useSystemCredentials) {
      if (provider === 'b2_emergency') {
        const cleanKeyId = String(keyId || accessKeyId || '').trim();
        const cleanAppKey = String(applicationKey || secretAccessKey || '').trim();
        if (!endpoint || !region || !bucket || !cleanKeyId || !cleanAppKey) {
          return res.status(400).json({
            error: 'endpoint, region, bucket, keyId, and applicationKey are required for Backblaze B2',
          });
        }
        updateSet.sealed_config = sealSecret(
          JSON.stringify({
            endpoint: String(endpoint).trim(),
            region: String(region).trim(),
            bucket: String(bucket).trim(),
            keyId: cleanKeyId,
            applicationKey: cleanAppKey,
          })
        );
      } else {
        const cleanAk = String(accessKeyId || '').trim();
        const cleanSk = String(secretAccessKey || '').trim();
        if (!endpoint || !bucket || !cleanAk || !cleanSk) {
          return res.status(400).json({
            error: 'endpoint, bucket, accessKeyId, and secretAccessKey are required',
          });
        }
        updateSet.sealed_config = sealSecret(
          JSON.stringify({
            endpoint: String(endpoint).trim(),
            region: String(region || 'auto').trim(),
            bucket: String(bucket).trim(),
            accessKeyId: cleanAk,
            secretAccessKey: cleanSk,
          })
        );
      }
    }

    if (mode && VALID_PROVIDER_MODES.includes(String(mode))) {
      updateSet.mode = String(mode);
    } else if (!existing?.mode) {
      updateSet.mode = provider === 'filebase' ? 'lru_cache' : provider === 'b2_emergency' ? 'emergency' : 'staging';
    }
    if (priority !== undefined && Number.isFinite(Number(priority))) {
      updateSet.priority = Math.max(1, Math.min(100, Math.trunc(Number(priority))));
    }
    if (budgetBytes !== undefined && Number(budgetBytes) > 0) {
      updateSet.budget_bytes = Math.trunc(Number(budgetBytes));
    }
    if (autoDeleteAfterAck !== undefined) {
      updateSet.auto_delete_after_ack = Boolean(autoDeleteAfterAck);
    }

    const updateDoc = useSystemCredentials
      ? { $set: updateSet, $unset: { sealed_config: '' }, $setOnInsert: { created_at: now } }
      : { $set: updateSet, $setOnInsert: { created_at: now } };

    await cfgCol.updateOne({ id }, updateDoc, { upsert: true });

    await maybeAutoSelectGDrivePrimary(updateSet.mode || existing?.mode || 'staging');

    await logAudit({
      userId: req.session.userId,
      eventType: 'CLOUD_PROVIDER_CONNECTED',
      ipAddress: req.ip,
      details: { provider, useSystemCredentials: Boolean(useSystemCredentials), mode: updateSet.mode },
    });

    recordActivityEvent({
      userId: req.session.userId,
      category: 'provider',
      action: 'provider_connected',
      provider,
      status: 'ok',
    }).catch(() => {});

    const summary = await getStagingUsageSummary(req.session.userId);
    return res.json({ ok: true, providerControls: sanitizeProviderControls(summary.providerControls) });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to connect provider' });
  }
});

// Modify behavior mode, enable/disable, priority, quota, or auto-delete rules for a provider
router.patch('/providers/:provider', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const userId = req.authUserId;
    const provider = String(req.params.provider || '').trim();
    if (!VALID_S3_PROVIDERS.has(provider)) {
      return res.status(400).json({ error: 'Unsupported provider' });
    }
    const { enabled, mode, priority, budgetBytes, autoDeleteAfterAck } = req.body || {};
    const cfgCol = await col('cloud_provider_configs');
    const id = `${userId}:${provider}`;
    const now = new Date();
    const updateSet = {
      id,
      user_id: userId,
      provider,
      updated_at: now,
    };

    if (enabled !== undefined) {
      updateSet.enabled = Boolean(enabled);
      if (enabled) updateSet.disconnected = false;
    }
    if (mode !== undefined) {
      if (!VALID_PROVIDER_MODES.includes(String(mode))) {
        return res.status(400).json({ error: `Invalid mode. Use: ${VALID_PROVIDER_MODES.join(', ')}` });
      }
      updateSet.mode = String(mode);
      if (autoDeleteAfterAck === undefined) {
        updateSet.auto_delete_after_ack = mode === 'staging' || mode === 'emergency';
      }
      if (mode !== 'disabled' && enabled === undefined) {
        updateSet.enabled = true;
        updateSet.disconnected = false;
      }
    }
    if (priority !== undefined && Number.isFinite(Number(priority))) {
      updateSet.priority = Math.max(1, Math.min(100, Math.trunc(Number(priority))));
    }
    if (budgetBytes !== undefined && Number(budgetBytes) > 0) {
      updateSet.budget_bytes = Math.trunc(Number(budgetBytes));
    }
    if (autoDeleteAfterAck !== undefined) {
      updateSet.auto_delete_after_ack = Boolean(autoDeleteAfterAck);
    }

    await cfgCol.updateOne(
      { id },
      { $set: updateSet, $setOnInsert: { created_at: now } },
      { upsert: true }
    );
    const summary = await getStagingUsageSummary(userId);
    return res.json({ ok: true, providerControls: sanitizeProviderControls(summary.providerControls) });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to update provider settings' });
  }
});

// Disconnect an S3 provider (disables it & clears any user-supplied credentials)
router.delete('/providers/:provider', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const userId = req.authUserId;
    const provider = String(req.params.provider || '').trim();
    if (!VALID_S3_PROVIDERS.has(provider)) {
      return res.status(400).json({ error: 'Unsupported provider' });
    }
    const cfgCol = await col('cloud_provider_configs');
    const id = `${userId}:${provider}`;
    const now = new Date();
    await cfgCol.updateOne(
      { id },
      {
        $set: {
          id,
          user_id: userId,
          provider,
          enabled: false,
          disconnected: true,
          mode: 'disabled',
          updated_at: now,
        },
        $unset: { sealed_config: '' },
        $setOnInsert: { created_at: now },
      },
      { upsert: true }
    );
    await maybeAutoSelectGDrivePrimary('disabled');

    await logAudit({
      userId,
      eventType: 'CLOUD_PROVIDER_DISCONNECTED',
      ipAddress: req.ip,
      details: { provider },
    });
    recordActivityEvent({
      userId,
      category: 'provider',
      action: 'provider_disconnected',
      provider,
      status: 'ok',
    }).catch(() => {});
    const summary = await getStagingUsageSummary(userId);
    return res.json({ ok: true, providerControls: sanitizeProviderControls(summary.providerControls) });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to disconnect provider' });
  }
});

// Verify S3 provider presign + connectivity
router.post('/providers/:provider/test', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const userId = req.authUserId;
    const provider = String(req.params.provider || '').trim();
    if (!VALID_S3_PROVIDERS.has(provider)) {
      return res.status(400).json({ error: 'Unsupported provider' });
    }
    const inst = await getProviderInstanceForUser(userId, provider);
    if (!inst || !inst.isConfigured()) {
      return res.status(400).json({ ok: false, error: `${provider} is disconnected or missing credentials` });
    }
    const probeKey = provider === 'b2_emergency' ? 'emergency-staging/__cloudora_probe' : 'staging/__cloudora_probe';
    const check = await inst.headObject(probeKey);
    return res.json({ ok: true, reachable: true, probeExists: Boolean(check?.exists) });
  } catch (err) {
    return res.status(502).json({ ok: false, error: err.message || 'Connection test failed' });
  }
});

// ---------------- Google Drive Multi-Account Pool Routes ----------------

// Save per-user Google OAuth Client ID + Secret in encrypted MongoDB so direct Google Login works without .env
router.post('/google-drive/oauth-app', requireAuth, async (req, res) => {
  try {
    const { clientId = '', clientSecret = '', redirectUri = '' } = req.body || {};
    const saved = await saveUserGoogleOAuthApp(req.session.userId, { clientId, clientSecret, redirectUri });
    return res.json({ ok: true, clientId: saved.clientId, redirectUri: saved.redirectUri });
  } catch (err) {
    return res.status(err.status || 400).json({ error: err.message || 'Failed to save Google OAuth App' });
  }
});

router.get('/google-drive/auth-url', requireAuth, async (req, res) => {
  try {
    const origin = String(req.query.origin || req.headers.origin || '').trim().replace(/\/+$/, '');
    const savedApp = await getUserGoogleOAuthApp(req.session.userId);
    const callbackPath = '/api/cloud/google-drive/callback';
    const apiCallback = req.headers.host ? `${req.protocol}://${req.headers.host}${callbackPath}` : '';
    const fallbackRedirect = resolveGoogleDriveRedirectUri({
      origin,
      apiCallback,
      savedRedirectUri: savedApp?.redirectUri || '',
      configuredRedirectUri: config.googleDrive.redirectUri,
    });
    const customClientId = String(req.query.clientId || savedApp?.clientId || config.googleDrive.clientId || '').trim();
    const state = signOAuthState({
      userId: req.session.userId,
      redirectUri: fallbackRedirect,
      returnOrigin: origin,
      clientId: customClientId,
      exp: Date.now() + 15 * 60 * 1000,
    });
    const authUrl = buildGoogleAuthUrl({
      state,
      redirectUri: fallbackRedirect,
      clientId: customClientId,
    });
    return res.json({ authUrl, redirectUri: fallbackRedirect });
  } catch (err) {
    return res.status(err.status || 400).json({ error: err.message || 'Cannot build Google Drive OAuth URL' });
  }
});

router.get('/google-drive/callback', async (req, res) => {
  if (isGoogleLoginState(req.query?.state)) {
    return handleGoogleLoginCallback(req, res);
  }
  try {
    const { code, state, error: oauthErr } = req.query || {};
    if (oauthErr) {
      return res.status(400).send(`Google Drive authorization cancelled: ${String(oauthErr)}`);
    }
    const parsedState = verifyOAuthState(state);
    const savedApp = await getUserGoogleOAuthApp(parsedState.userId);
    const effClientId = parsedState.clientId || savedApp?.clientId || config.googleDrive.clientId || '';
    const effClientSecret = savedApp?.clientSecret || config.googleDrive.clientSecret || '';

    const tokens = await exchangeGoogleAuthCode({
      code: String(code || ''),
      redirectUri: parsedState.redirectUri,
      clientId: effClientId,
      clientSecret: effClientSecret,
    });
    if (!tokens.refreshToken) {
      return res
        .status(400)
        .send('Google did not return a refresh_token. Revoke previous access in Google Account and reconnect with consent.');
    }
    const email = await fetchGoogleUserEmail(tokens.accessToken);
    const drivesCol = await col('google_drive_accounts');
    const existingStagingDrive = await drivesCol.findOne({
      user_id: parsedState.userId,
      mode: 'staging',
      enabled: { $ne: false },
    });
    const acc = await connectDriveAccountWithTokens({
      userId: parsedState.userId,
      email,
      refreshToken: tokens.refreshToken,
      clientId: savedApp?.clientId || '',
      clientSecret: savedApp?.clientSecret || '',
      mode: existingStagingDrive ? undefined : 'staging',
    });
    await ensureDriveVaultFolder(acc).catch(() => {});
    await refreshDriveAccountQuota(acc).catch(() => {});
    await maybeAutoSelectGDrivePrimary(acc.mode);

    const targetOrigin = parsedState.returnOrigin || '/';
    const redirectTarget = `${String(targetOrigin).replace(/\/+$/, '')}/?gdrive=connected`;
    return res.redirect(302, redirectTarget);
  } catch (err) {
    return res.status(400).send(`Google Drive connection failed: ${err.message || 'Unknown error'}`);
  }
});

// Direct credential/refresh-token connection (for multi-account or self-hosted setups without server env vars)
router.post('/google-drive/connect-token', requireAuth, async (req, res) => {
  try {
    const {
      email = '',
      label = '',
      refreshToken = '',
      clientId = '',
      clientSecret = '',
      mode = 'lru_cache',
      limitBytes,
      reservedScratchBytes,
      skipVerify = false,
      mockAccessToken = '',
    } = req.body || {};

    if (!refreshToken && !mockAccessToken) {
      return res.status(400).json({ error: 'refreshToken is required' });
    }
    const acc = await connectDriveAccountWithTokens({
      userId: req.session.userId,
      email,
      label,
      refreshToken: String(refreshToken).trim(),
      clientId: String(clientId).trim(),
      clientSecret: String(clientSecret).trim(),
      mode,
      limitBytes: limitBytes ? Number(limitBytes) : undefined,
      reservedScratchBytes: reservedScratchBytes !== undefined ? Number(reservedScratchBytes) : undefined,
      mockAccessToken: config.useInMemoryDb ? String(mockAccessToken || '') : '',
    });

    if (!skipVerify && !acc.mock_access_token) {
      await mintAccessTokenForAccount(acc);
      await ensureDriveVaultFolder(acc);
      await refreshDriveAccountQuota(acc).catch(() => {});
    }

    await maybeAutoSelectGDrivePrimary(acc.mode);

    await logAudit({
      userId: req.session.userId,
      eventType: 'GOOGLE_DRIVE_CONNECTED',
      ipAddress: req.ip,
      details: { accountId: acc.id, email: acc.email, mode: acc.mode },
    });

    const summary = await getStagingUsageSummary(req.session.userId);
    return res.status(201).json({ ok: true, accountId: acc.id, gdrive: summary.gdrive });
  } catch (err) {
    return res.status(err.status || 400).json({ error: err.message || 'Failed to connect Google Drive account' });
  }
});

router.patch('/google-drive/accounts/:id', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const userId = req.authUserId;
    const drivesCol = await col('google_drive_accounts');
    const acc = await drivesCol.findOne({ id: req.params.id, user_id: userId });
    if (!acc) return res.status(404).json({ error: 'Google Drive account not found' });

    const { enabled, mode, priority, label, limitBytes, reservedScratchBytes } = req.body || {};
    const updateSet = { updated_at: new Date() };
    if (enabled !== undefined) updateSet.enabled = Boolean(enabled);
    if (mode !== undefined) {
      if (!VALID_PROVIDER_MODES.includes(String(mode))) {
        return res.status(400).json({ error: `Invalid mode. Use: ${VALID_PROVIDER_MODES.join(', ')}` });
      }
      updateSet.mode = String(mode);
      if (mode !== 'disabled' && enabled === undefined) updateSet.enabled = true;
    }
    if (priority !== undefined && Number.isFinite(Number(priority))) {
      updateSet.priority = Math.max(1, Math.min(100, Math.trunc(Number(priority))));
    }
    if (label !== undefined) updateSet.label = String(label).trim().slice(0, 80);
    if (limitBytes !== undefined && Number(limitBytes) > 0) updateSet.limit_bytes = Math.trunc(Number(limitBytes));
    if (reservedScratchBytes !== undefined && Number(reservedScratchBytes) >= 0) {
      updateSet.reserved_scratch_bytes = Math.trunc(Number(reservedScratchBytes));
    }

    await drivesCol.updateOne({ id: acc.id }, { $set: updateSet });
    const summary = await getStagingUsageSummary(userId);
    return res.json({ ok: true, gdrive: summary.gdrive });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to update Google Drive account' });
  }
});

router.post('/google-drive/accounts/:id/refresh-quota', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const userId = req.authUserId;
    const drivesCol = await col('google_drive_accounts');
    const acc = await drivesCol.findOne({ id: req.params.id, user_id: userId });
    if (!acc) return res.status(404).json({ error: 'Google Drive account not found' });

    await refreshDriveAccountQuota(acc);
    await ensureDriveVaultFolder(acc);
    const summary = await getStagingUsageSummary(userId);
    return res.json({ ok: true, gdrive: summary.gdrive });
  } catch (err) {
    return res.status(err.status || 502).json({ error: err.message || 'Failed to refresh Drive quota' });
  }
});

router.post('/google-drive/accounts/:id/token', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const userId = req.authUserId;
    const drivesCol = await col('google_drive_accounts');
    const acc = await drivesCol.findOne({ id: req.params.id, user_id: userId });
    if (!acc) return res.status(404).json({ error: 'Google Drive account not found' });

    const accessToken = await mintAccessTokenForAccount(acc);
    return res.json({
      ok: true,
      accountId: acc.id,
      email: acc.email || '',
      accessToken,
      expiresInSec: 3000,
    });
  } catch (err) {
    return res.status(err.status || 502).json({ error: err.message || 'Failed to mint Drive access token' });
  }
});

router.post('/google-drive/accounts/:id/evict', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const userId = req.authUserId;
    const bytesToFree = Math.max(1, Number(req.body?.bytesToFree || 256 * 1024 * 1024));
    const pool = await getUserDrivePoolStats(userId);
    const accStat = pool.accounts.find((a) => a.id === req.params.id);
    if (!accStat) return res.status(404).json({ error: 'Google Drive account not found' });

    const resEvict = await evictOldestDriveObjects(userId, accStat, accStat.freeUsableBytes + bytesToFree);
    const summary = await getStagingUsageSummary(userId);
    return res.json({ ok: true, ...resEvict, gdrive: summary.gdrive });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'LRU eviction failed' });
  }
});

// Purge ALL stored data inside a specific S3 cloud provider for this user
router.post('/providers/:provider/purge', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const userId = req.authUserId;
    const provider = String(req.params.provider || '').trim();
    if (!VALID_S3_PROVIDERS.has(provider)) {
      return res.status(400).json({ error: 'Unsupported provider' });
    }
    // Purging is a cleanup action and must remain available when a configured provider is paused.
    const inst = await getProviderInstanceForUser(userId, provider);
    if (!inst?.isConfigured()) {
      return res.status(503).json({
        error: `${provider} is disconnected or not configured`,
        code: 'PROVIDER_NOT_ENABLED',
      });
    }
    const cacheCol = await col('file_metadata_cache');
    const jobsCol = await col('delivery_jobs');

    const docs = await cacheCol
      .find({
        user_id: userId,
        $or: [
          { cloud_cache_provider: provider },
          ...(provider === 'filebase' ? [{ filebase_object_key: { $exists: true, $ne: '' } }] : []),
          { video_cache_provider: provider },
          { video_cache_stage_provider: provider },
          ...(provider === 'b2_emergency'
            ? [
                { b2_object_key: { $exists: true, $ne: '' } },
                { b2_head_key: { $exists: true, $ne: '' } },
                { b2_stage_key: { $exists: true, $ne: '' } },
              ]
            : []),
        ],
      })
      .toArray();

    let deletedCount = 0;
    let deletedBytes = 0;
    const deletedObjectKeys = new Set();
    const deleteProviderObject = async (objectKey, bytes = 0) => {
      if (!objectKey || deletedObjectKeys.has(objectKey)) return false;
      const deleted = await inst.deleteObject(objectKey);
      if (!deleted) {
        throw Object.assign(new Error(`Failed to delete object from ${provider}`), {
          status: 502,
        });
      }
      deletedObjectKeys.add(objectKey);
      deletedCount += 1;
      deletedBytes += Math.max(0, Number(bytes) || 0);
      return true;
    };

    for (const d of docs) {
      const unsetSet = {};
      if (d.cloud_cache_provider === provider && d.cloud_cache_key) {
        await deleteProviderObject(d.cloud_cache_key, d.cloud_cache_size || d.size);
        Object.assign(unsetSet, { cloud_cache_provider: '', cloud_cache_key: '', cloud_cache_size: '', cloud_cache_last_accessed_at: '' });
      }
      if (provider === 'filebase' && d.filebase_object_key) {
        if (d.filebase_object_key !== d.cloud_cache_key) {
          await deleteProviderObject(d.filebase_object_key, d.filebase_size || d.size);
        }
        Object.assign(unsetSet, { filebase_object_key: '', filebase_size: '', filebase_last_accessed_at: '' });
      }
      if (d.video_cache_provider === provider && d.video_cache_key) {
        await deleteProviderObject(d.video_cache_key, d.video_cache_size);
        Object.assign(unsetSet, {
          video_cache_provider: '',
          video_cache_key: '',
          video_cache_size: '',
          video_cache_chunks: '',
          video_cache_tail_index: '',
          video_cache_is_preview: '',
          video_cache_is_partial_preview: '',
          video_cache_last_accessed_at: '',
        });
      }
      if (d.video_cache_stage_provider === provider && d.video_cache_stage_key) {
        await deleteProviderObject(d.video_cache_stage_key);
        Object.assign(unsetSet, { video_cache_stage_provider: '', video_cache_stage_key: '', video_cache_stage_at: '' });
      }
      if (provider === 'b2_emergency') {
        if (d.b2_object_key) {
          await deleteProviderObject(d.b2_object_key, d.size);
          Object.assign(unsetSet, { b2_object_key: '' });
        }
        if (d.b2_head_key && d.b2_head_key !== d.video_cache_key) {
          await deleteProviderObject(d.b2_head_key, d.b2_head_size);
        }
        if (d.b2_stage_key && d.b2_stage_key !== d.video_cache_stage_key) {
          await deleteProviderObject(d.b2_stage_key);
        }
        Object.assign(unsetSet, { b2_head_key: '', b2_head_size: '', b2_stage_key: '', b2_stage_at: '' });
      }
      if (Object.keys(unsetSet).length > 0) {
        const hasRemainingCloud = Boolean(
          d.drive_file_id ||
            (d.cloud_cache_provider && d.cloud_cache_provider !== provider && d.cloud_cache_key) ||
            (provider !== 'filebase' && d.filebase_object_key) ||
          (d.video_cache_provider && d.video_cache_provider !== provider && d.video_cache_key) ||
          (provider !== 'b2_emergency' && (d.b2_object_key || d.b2_head_key || d.b2_stage_key))
        );
        await cacheCol.updateOne(
          { id: d.id },
          {
            $unset: unsetSet,
            $set: { storage_backend: hasRemainingCloud ? 'hybrid' : 'agent', updated_at: new Date() },
          }
        );
      }
    }

    const jobs = await jobsCol.find({ user_id: userId, provider, object_key: { $exists: true, $ne: '' } }).toArray();
    for (const j of jobs) {
      await deleteProviderObject(j.object_key, j.encrypted_size);
      await jobsCol.updateOne(
        { id: j.id },
        {
          $unset: { object_key: '' },
          $set: { status: 'CANCELLED', cleanup_done: true, updated_at: new Date() },
        }
      );
    }

    await logAudit({
      userId,
      eventType: 'CLOUD_PROVIDER_PURGED',
      ipAddress: req.ip,
      details: { provider, deletedCount, deletedBytes },
    });

    const summary = await getStagingUsageSummary(userId);
    return res.json({ ok: true, provider, deletedCount, deletedBytes, summary });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to delete provider data' });
  }
});

// Purge ALL stored data inside a specific Google Drive account for this user
router.post('/google-drive/accounts/:id/purge', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const userId = req.authUserId;
    const drivesCol = await col('google_drive_accounts');
    const acc = await drivesCol.findOne({ id: req.params.id, user_id: userId });
    if (!acc) return res.status(404).json({ error: 'Google Drive account not found' });

    const cacheCol = await col('file_metadata_cache');
    const jobsCol = await col('delivery_jobs');
    const docs = await cacheCol
      .find({
        user_id: userId,
        $or: [{ drive_account_id: acc.id }, { video_cache_account_id: acc.id }, { drive_thumb_account_id: acc.id }],
      })
      .toArray();

    let deletedCount = 0;
    let deletedBytes = 0;
    for (const d of docs) {
      if (d.is_thumb_pack && d.drive_account_id === acc.id && d.drive_file_id) {
        await deleteDriveFile(acc, d.drive_file_id).catch(() => {});
        deletedCount += 1;
        deletedBytes += Number(d.drive_size || d.size || 0);
        await cacheCol.deleteOne({ id: d.id });
        continue;
      }
      const unsetSet = {};
      if (d.drive_account_id === acc.id && d.drive_file_id) {
        await deleteDriveFile(acc, d.drive_file_id).catch(() => {});
        deletedCount += 1;
        deletedBytes += Number(d.drive_size || d.size || 0);
        Object.assign(unsetSet, { drive_account_id: '', drive_file_id: '', drive_size: '', drive_last_accessed_at: '' });
      }
      if (d.video_cache_account_id === acc.id && (d.video_cache_file_id || d.drive_head_id)) {
        const vcFid = d.video_cache_file_id || d.drive_head_id;
        await deleteDriveFile(acc, vcFid).catch(() => {});
        deletedCount += 1;
        deletedBytes += Number(d.video_cache_size || d.b2_head_size || 0);
        Object.assign(unsetSet, {
          video_cache_provider: '',
          video_cache_account_id: '',
          video_cache_file_id: '',
          video_cache_size: '',
          video_cache_last_accessed_at: '',
          drive_head_id: '',
        });
      }
      if (d.drive_thumb_account_id === acc.id && (d.drive_thumb_id || d.thumb_pack_drive_id)) {
        if (d.drive_thumb_id) {
          await deleteDriveFile(acc, d.drive_thumb_id).catch(() => {});
          deletedCount += 1;
        }
        Object.assign(unsetSet, {
          drive_thumb_account_id: '',
          drive_thumb_id: '',
          thumb_pack_drive_id: '',
          thumb_offset: '',
          thumb_length: '',
        });
      }
      if (Object.keys(unsetSet).length > 0) {
        const hasRemainingCloud = Boolean(
          d.cloud_cache_key || d.filebase_object_key || (d.video_cache_key && d.video_cache_provider !== 'gdrive') || d.b2_head_key
        );
        await cacheCol.updateOne(
          { id: d.id },
          {
            $unset: unsetSet,
            $set: { storage_backend: hasRemainingCloud ? 'hybrid' : 'agent', updated_at: new Date() },
          }
        );
      }
    }

    const jobs = await jobsCol.find({ user_id: userId, provider: 'gdrive', drive_account_id: acc.id }).toArray();
    for (const j of jobs) {
      if (j.drive_file_id) {
        await deleteDriveFile(acc, j.drive_file_id).catch(() => {});
        deletedCount += 1;
        deletedBytes += Number(j.encrypted_size || 0);
      }
      await jobsCol.updateOne(
        { id: j.id },
        {
          $unset: { drive_file_id: '' },
          $set: { status: 'CANCELLED', cleanup_done: true, updated_at: new Date() },
        }
      );
    }

    await refreshDriveAccountQuota(acc).catch(() => {});
    await logAudit({
      userId,
      eventType: 'GOOGLE_DRIVE_PURGED',
      ipAddress: req.ip,
      details: { accountId: acc.id, email: acc.email, deletedCount, deletedBytes },
    });

    const summary = await getStagingUsageSummary(userId);
    return res.json({ ok: true, accountId: acc.id, deletedCount, deletedBytes, gdrive: summary.gdrive });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to delete Google Drive data' });
  }
});

router.delete('/google-drive/accounts/:id', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const userId = req.authUserId;
    const drivesCol = await col('google_drive_accounts');
    const acc = await drivesCol.findOne({ id: req.params.id, user_id: userId });
    if (!acc) return res.status(404).json({ error: 'Google Drive account not found' });

    await drivesCol.deleteOne({ id: acc.id, user_id: userId });

    // Clear Drive location pointers referencing the disconnected account (Agent phone copy remains safe)
    const cacheCol = await col('file_metadata_cache');
    await cacheCol.updateMany(
      { user_id: userId, drive_account_id: acc.id },
      {
        $unset: {
          drive_account_id: '',
          drive_file_id: '',
          drive_size: '',
          drive_last_accessed_at: '',
        },
        $set: { storage_backend: 'agent' },
      }
    );

    await maybeAutoSelectGDrivePrimary(acc.mode);

    await logAudit({
      userId,
      eventType: 'GOOGLE_DRIVE_DISCONNECTED',
      ipAddress: req.ip,
      details: { accountId: acc.id, email: acc.email },
    });

    const summary = await getStagingUsageSummary(userId);
    return res.json({ ok: true, gdrive: summary.gdrive });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to disconnect Google Drive account' });
  }
});

// Live Two-Way Data Flow Logs (shows direction, cloud service & account/role used per transfer)
router.get('/flow-logs', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const limit = Number(req.query.limit || 100);
    const logs = await listFlowLogs(req.authUserId, limit);
    return res.json({ ok: true, logs });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to read flow logs' });
  }
});

router.delete('/flow-logs', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const deletedCount = await clearFlowLogs(req.authUserId);
    return res.json({ ok: true, deletedCount });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to clear flow logs' });
  }
});

export default router;
