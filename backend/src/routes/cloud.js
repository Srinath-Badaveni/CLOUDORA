import crypto from 'crypto';
import { Router } from 'express';
import { config } from '../config.js';
import { col } from '../db/mongo.js';
import { requireAuth, requireAuthOrAgentDevice } from '../middleware/auth.js';
import {
  buildGoogleAuthUrl,
  connectDriveAccountWithTokens,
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
  getProviderInstanceForUser,
  getStagingUsageSummary,
  setPrimaryStagingProvider,
  VALID_PROVIDER_MODES,
} from '../services/storage/StorageProviderRouter.js';
import { logAudit } from '../utils/audit.js';
import { sealSecret, unsealSecret } from '../utils/secretSeal.js';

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
    const origin = String(req.query.origin || req.headers.origin || '').trim();
    const savedApp = await getUserGoogleOAuthApp(req.session.userId);
    const defaultCallback = origin
      ? `${origin.replace(/\/+$/, '')}/api/cloud/google-drive/callback`
      : req.headers.host
      ? `${req.protocol}://${req.headers.host}/api/cloud/google-drive/callback`
      : '';
    const fallbackRedirect = savedApp?.redirectUri || defaultCallback || config.googleDrive.redirectUri;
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
    const acc = await connectDriveAccountWithTokens({
      userId: parsedState.userId,
      email,
      refreshToken: tokens.refreshToken,
      clientId: savedApp?.clientId || '',
      clientSecret: savedApp?.clientSecret || '',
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

export default router;
