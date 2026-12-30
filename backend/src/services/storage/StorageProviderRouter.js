import { config } from '../../config.js';
import { col } from '../../db/mongo.js';
import { unsealSecret } from '../../utils/secretSeal.js';
import { BackblazeB2EmergencyProvider } from './BackblazeB2EmergencyProvider.js';
import { DbbyteStorageProvider } from './DbbyteStorageProvider.js';
import { FilebaseStorageProvider } from './FilebaseStorageProvider.js';
import {
  canPickDriveAccountForWrite,
  getUserDrivePoolStats,
  getUserGoogleOAuthApp,
  isGoogleOAuthAvailable,
  pickDriveAccountForWrite,
  pruneUntouchedAgentRetrieveDriveObjects,
} from './GoogleDrivePoolProvider.js';
import { TigrisStorageProvider } from './TigrisStorageProvider.js';

const ACTIVE_STAGING_STATUSES = [
  'WAITING_UPLOAD',
  'UPLOADING_TO_STAGING',
  'STAGED',
  'WAITING_FOR_AGENT',
  'AGENT_CONNECTED',
  'DELIVERING',
  'VERIFYING',
  'FAILED_RETRYABLE',
];

export const VALID_PROVIDER_MODES = ['staging', 'lru_cache', 'important_only', 'video_cache', 'agent_retrieve', 'drop', 'emergency', 'disabled'];

function getCloudCacheRole(doc) {
  if (doc?.cloud_cache_role) return doc.cloud_cache_role;
  if (doc?.pinned_important) return 'important_only';
  const key = String(doc?.cloud_cache_key || doc?.filebase_object_key || '');
  if (key.startsWith('retrieve/')) return 'agent_retrieve';
  if (key.startsWith('important/')) return 'important_only';
  return 'lru_cache';
}

function getS3ProviderDefaults() {
  return {
    tigris: {
      defaultMode: 'staging',
      defaultPriority: 2,
      budgetBytes: config.tigris.freeStorageBudgetBytes,
      autoDeleteAfterAck: true,
    },
    dbbyte: {
      defaultMode: 'staging',
      defaultPriority: 3,
      budgetBytes: config.dbbyte.freeStorageBudgetBytes,
      autoDeleteAfterAck: true,
    },
    filebase: {
      defaultMode: 'lru_cache',
      defaultPriority: 4,
      budgetBytes: config.filebase.maxQuotaBytes,
      autoDeleteAfterAck: false,
    },
    b2_emergency: {
      defaultMode: 'emergency',
      defaultPriority: 5,
      budgetBytes: config.b2.maxQuotaBytes,
      autoDeleteAfterAck: true,
    },
  };
}

function currentMonth() {
  const d = new Date();
  return `${d.getUTCFullYear()}-${String(d.getUTCMonth() + 1).padStart(2, '0')}`;
}

export async function getPrimaryStagingProvider() {
  const usageCol = await col('storage_provider_usage');
  const doc = await usageCol.findOne({ id: 'routing:config' });
  const p = doc?.primary_staging_provider;
  if (p === 'dbbyte' || p === 'filebase' || p === 'gdrive') return p;
  return 'tigris';
}

export async function getZeroRenderOnlineUploads() {
  const usageCol = await col('storage_provider_usage');
  const doc = await usageCol.findOne({ id: 'routing:config' });
  return doc?.zero_render_online_uploads !== undefined ? Boolean(doc.zero_render_online_uploads) : true;
}

export async function setZeroRenderOnlineUploads(enabled) {
  const usageCol = await col('storage_provider_usage');
  const val = Boolean(enabled);
  await usageCol.updateOne(
    { id: 'routing:config' },
    { $set: { id: 'routing:config', zero_render_online_uploads: val, updated_at: new Date() } },
    { upsert: true }
  );
  return val;
}

export async function setPrimaryStagingProvider(provider) {
  const normalized =
    provider === 'dbbyte' || provider === 'filebase' || provider === 'tigris' || provider === 'gdrive'
      ? provider
      : null;
  if (!normalized) {
    throw new Error('primaryProvider must be "gdrive", "tigris", "dbbyte", or "filebase"');
  }
  const usageCol = await col('storage_provider_usage');
  await usageCol.updateOne(
    { id: 'routing:config' },
    { $set: { id: 'routing:config', primary_staging_provider: normalized, updated_at: new Date() } },
    { upsert: true }
  );
  return normalized;
}

function buildProviderFromCreds(providerName, credsOverride = null) {
  if (providerName === 'tigris') return new TigrisStorageProvider(credsOverride);
  if (providerName === 'dbbyte') return new DbbyteStorageProvider(credsOverride);
  if (providerName === 'filebase') return new FilebaseStorageProvider(credsOverride);
  if (providerName === 'b2_emergency') return new BackblazeB2EmergencyProvider(credsOverride);
  return null;
}

/**
 * Loads per-user runtime controls and sealed custom credentials for Tigris, DBByte, Filebase, and Backblaze B2.
 */
export async function getUserProviderControlMap(userId) {
  const map = {};
  let userDocs = [];
  if (userId) {
    const cfgCol = await col('cloud_provider_configs');
    userDocs = await cfgCol.find({ user_id: String(userId) }).toArray();
  }
  const docByProvider = new Map(userDocs.map((d) => [d.provider, d]));

  for (const [name, def] of Object.entries(getS3ProviderDefaults())) {
    const doc = docByProvider.get(name);
    let customCreds = null;
    if (doc?.sealed_config) {
      try {
        customCreds = JSON.parse(unsealSecret(doc.sealed_config));
      } catch {
        customCreds = null;
      }
    }
    const inst = buildProviderFromCreds(name, customCreds);
    const sysInst = buildProviderFromCreds(name, null);
    const disconnected = Boolean(doc?.disconnected);
    const configured = Boolean(inst?.isConfigured());
    const enabled = doc?.enabled !== undefined ? Boolean(doc.enabled) && !disconnected : configured;
    const mode = VALID_PROVIDER_MODES.includes(doc?.mode)
      ? doc.mode
      : name === 'b2_emergency' && customCreds && configured
      ? 'emergency'
      : def.defaultMode;
    const autoDeleteAfterAck =
      mode === 'lru_cache' || mode === 'important_only' || mode === 'video_cache' || mode === 'agent_retrieve'
        ? false
        : mode === 'staging' || mode === 'emergency'
        ? true
        : doc?.auto_delete_after_ack !== undefined
        ? Boolean(doc.auto_delete_after_ack)
        : def.autoDeleteAfterAck;

    map[name] = {
      provider: name,
      configured: disconnected ? false : configured,
      systemConfigured: Boolean(sysInst?.isConfigured()),
      hasCustomCredentials: Boolean(customCreds),
      disconnected,
      enabled: enabled && mode !== 'disabled',
      mode,
      priority: Number(doc?.priority ?? def.defaultPriority),
      budgetBytes: Number(doc?.budget_bytes || def.budgetBytes),
      autoDeleteAfterAck,
      customMeta: customCreds
        ? {
            endpoint: customCreds.endpoint || '',
            region: customCreds.region || '',
            bucket: customCreds.bucket || '',
          }
        : null,
      credentials: disconnected ? null : customCreds,
    };
  }
  return map;
}

export async function getProviderInstanceForUser(userId, providerName) {
  if (!userId) return buildProviderFromCreds(providerName, null);
  const controls = await getUserProviderControlMap(userId);
  const ctrl = controls[providerName];
  if (!ctrl || ctrl.disconnected) return null;
  return buildProviderFromCreds(providerName, ctrl.credentials || null);
}

/**
 * Strict lookup: returns a configured provider ONLY if the user has NOT disabled, paused, or disconnected it.
 */
export async function getEnabledProviderForUser(userId, providerName, allowedModes = null) {
  if (!userId) return buildProviderFromCreds(providerName, null);
  const controls = await getUserProviderControlMap(userId);
  const ctrl = controls[providerName];
  if (!ctrl || !ctrl.enabled || !ctrl.configured || ctrl.disconnected || ctrl.mode === 'disabled') {
    return null;
  }
  if (allowedModes && !allowedModes.includes(ctrl.mode)) return null;
  return buildProviderFromCreds(providerName, ctrl.credentials || null);
}

/**
 * Strict per-user Backblaze B2 runtime state so pausing/disabling/disconnecting B2 blocks all B2 endpoints.
 */
export async function getUserB2RuntimeConfig(userId) {
  const controls = await getUserProviderControlMap(userId);
  const ctrl = controls.b2_emergency;
  const enabled = Boolean(ctrl && ctrl.enabled && ctrl.configured && !ctrl.disconnected && ctrl.mode !== 'disabled');
  const videoCacheAllowed = Boolean(enabled && ctrl?.mode === 'video_cache');
  const creds = ctrl?.credentials;
  const overrideConfig =
    creds && creds.endpoint && creds.bucket && (creds.keyId || creds.accessKeyId) && (creds.applicationKey || creds.secretAccessKey)
      ? {
          endpoint: creds.endpoint,
          region: creds.region || 'auto',
          bucket: creds.bucket,
          keyId: creds.keyId || creds.accessKeyId,
          applicationKey: creds.applicationKey || creds.secretAccessKey,
        }
      : null;
  return {
    enabled,
    videoCacheAllowed,
    configured: Boolean(ctrl?.configured && !ctrl?.disconnected),
    mode: ctrl?.mode || 'emergency',
    maxQuotaBytes: Number(ctrl?.budgetBytes || config.b2.maxQuotaBytes),
    overrideConfig,
  };
}

/**
 * Returns aggregated Video Cache permission & usage across all clouds explicitly given role 'video_cache'
 * (Google Drive Pool, Tigris, DBByte, Filebase, and Backblaze B2).
 */
export async function getUserVideoCacheConfig(userId) {
  const summary = await getStagingUsageSummary(userId);
  const controls = summary.providerControls;
  const driveVcAccounts = (summary.gdrive?.accounts || []).filter(
    (a) => a.enabled && a.status !== 'reauth_required' && a.mode === 'video_cache'
  );
  const s3VcNames = ['tigris', 'dbbyte', 'filebase', 'b2_emergency'].filter((name) => {
    const c = controls[name];
    return c && c.enabled && c.configured && !c.disconnected && c.mode === 'video_cache';
  });

  const videoCacheAllowed = driveVcAccounts.length > 0 || s3VcNames.length > 0;
  let usedBytes = 0;
  let quotaBytes = 0;
  for (const acc of driveVcAccounts) {
    usedBytes += Number(acc.videoCacheBytes || 0);
    quotaBytes += Number(acc.limitBytes || 0);
  }
  for (const name of s3VcNames) {
    usedBytes += Number(summary[name === 'b2_emergency' ? 'b2EmergencyFallback' : name]?.videoCacheBytes || 0);
    quotaBytes += Number(controls[name]?.budgetBytes || 0);
  }

  const b2Cfg = await getUserB2RuntimeConfig(userId);
  return {
    enabled: videoCacheAllowed || b2Cfg.enabled,
    videoCacheAllowed,
    usedBytes: videoCacheAllowed ? usedBytes : Number(summary.b2?.activeBytes || 0),
    quotaBytes: videoCacheAllowed ? quotaBytes : b2Cfg.maxQuotaBytes,
    driveAccounts: driveVcAccounts,
    s3Providers: s3VcNames,
    b2Fallback: b2Cfg,
  };
}

async function getVideoCacheDocsForS3(cacheCol, userId, providerName) {
  const userFilter = userId ? { user_id: String(userId) } : {};
  if (providerName === 'b2_emergency') {
    return cacheCol
      .find({
        ...userFilter,
        $or: [
          { video_cache_provider: 'b2_emergency' },
          {
            b2_head_key: { $exists: true, $ne: '' },
            $or: [{ video_cache_provider: { $exists: false } }, { video_cache_provider: '' }, { video_cache_provider: 'b2_emergency' }],
          },
        ],
      })
      .toArray();
  }
  return cacheCol
    .find({
      ...userFilter,
      video_cache_provider: providerName,
      $or: [{ video_cache_key: { $exists: true, $ne: '' } }, { b2_head_key: { $exists: true, $ne: '' } }],
    })
    .toArray();
}

export async function evictOldestVideoCacheObjects(userId, providerName, bytesNeeded = 0) {
  const inst = await getEnabledProviderForUser(userId, providerName, ['video_cache']);
  const controls = userId ? await getUserProviderControlMap(userId) : null;
  const maxQuota = controls?.[providerName]?.budgetBytes || config.b2.maxQuotaBytes;
  if (!inst || !inst.isConfigured()) return 0;

  const cacheCol = await col('file_metadata_cache');
  const docs = await getVideoCacheDocsForS3(cacheCol, userId, providerName);
  let used = docs.reduce((sum, d) => sum + Number(d.video_cache_size || d.b2_head_size || 0), 0);
  if (providerName === 'b2_emergency') {
    const fullB2Docs = await cacheCol.find({ ...(userId ? { user_id: String(userId) } : {}), storage_backend: 'b2' }).toArray();
    used += fullB2Docs.reduce((sum, d) => sum + Number(d.size || 0), 0);
  }
  if (used + bytesNeeded <= maxQuota) return used;

  // Important-protected LRU eviction of oldest Head+Tail / preview caches
  const sorted = [...docs]
    .filter((d) => !d.pinned_important)
    .sort((a, b) => {
      const ta = new Date(a.video_cache_last_accessed_at || a.b2_last_accessed_at || a.cached_at || 0).getTime();
      const tb = new Date(b.video_cache_last_accessed_at || b.b2_last_accessed_at || b.cached_at || 0).getTime();
      return ta - tb;
    });

  for (const doc of sorted) {
    if (used + bytesNeeded <= maxQuota) break;
    const key = String(doc.video_cache_key || doc.b2_head_key || '');
    const freed = Number(doc.video_cache_size || doc.b2_head_size || 0);
    if (key) {
      await inst.deleteObject(key).catch(() => false);
    }
    const stillInCloud = Boolean(doc.drive_file_id || doc.cloud_cache_key || doc.filebase_object_key);
    await cacheCol.updateOne(
      { id: doc.id },
      {
        $set: { storage_backend: stillInCloud ? 'hybrid' : 'agent' },
        $unset: {
          video_cache_provider: '',
          video_cache_account_id: '',
          video_cache_file_id: '',
          video_cache_key: '',
          video_cache_size: '',
          video_cache_chunks: '',
          video_cache_tail_index: '',
          video_cache_is_preview: '',
          video_cache_is_partial_preview: '',
          video_cache_last_accessed_at: '',
          b2_head_key: '',
          b2_head_size: '',
          b2_head_chunks: '',
          b2_tail_chunk_index: '',
          b2_is_preview: '',
          b2_is_partial_preview: '',
          b2_last_accessed_at: '',
        },
      }
    );
    used = Math.max(0, used - freed);
  }
  return used;
}

async function canFitVideoCacheS3WithEviction(userId, providerName, bytesNeeded, controlsOverride = null) {
  const controls = controlsOverride || (userId ? await getUserProviderControlMap(userId) : {});
  const ctrl = controls?.[providerName];
  if (!ctrl || !ctrl.enabled || !ctrl.configured || ctrl.disconnected || ctrl.mode !== 'video_cache') return false;
  if (!(await getEnabledProviderForUser(userId, providerName, [ctrl.mode]))) return false;
  const maxQuota = Number(ctrl.budgetBytes || 0);
  if (maxQuota > 0 && bytesNeeded > maxQuota) return false;

  const cacheCol = await col('file_metadata_cache');
  const docs = await getVideoCacheDocsForS3(cacheCol, userId, providerName);
  let used = docs.reduce((sum, d) => sum + Number(d.video_cache_size || d.b2_head_size || 0), 0);
  if (providerName === 'b2_emergency') {
    const fullB2Docs = await cacheCol.find({ ...(userId ? { user_id: String(userId) } : {}), storage_backend: 'b2' }).toArray();
    used += fullB2Docs.reduce((sum, d) => sum + Number(d.size || 0), 0);
  }
  if (!maxQuota || used + bytesNeeded <= maxQuota) return true;
  const evictable = docs
    .filter((d) => !d.pinned_important)
    .reduce((sum, d) => sum + Number(d.video_cache_size || d.b2_head_size || 0), 0);
  return used - evictable + bytesNeeded <= maxQuota;
}

/**
 * Selects the best target cloud for storing Video Fast-Start Cache (.ht.clde2 / 360p preview)
 * strictly obeying user-permitted 'video_cache' role across Drive Pool + Tigris + DBByte + Filebase + B2.
 */
export async function selectVideoCacheTarget({ userId, bytesNeeded = 0 }) {
  const summary = await getStagingUsageSummary(userId);
  const controls = summary.providerControls;
  const rawPrimary = summary.routing?.primaryProvider || 'tigris';
  const size = Math.max(0, Number(bytesNeeded) || 0);

  const driveVcAccounts = (summary.gdrive?.accounts || []).filter(
    (a) => a.enabled && a.status !== 'reauth_required' && a.mode === 'video_cache'
  );
  const s3VcNames = ['tigris', 'dbbyte', 'filebase', 'b2_emergency']
    .filter((n) => {
      const c = controls[n];
      return c && c.enabled && c.configured && !c.disconnected && c.mode === 'video_cache';
    })
    .sort((a, b) => {
      if (a === rawPrimary) return -1;
      if (b === rawPrimary) return 1;
      return controls[a].priority - controls[b].priority;
    });

  const driveFirst = driveVcAccounts.length > 0 && (rawPrimary === 'gdrive' || !s3VcNames.includes(rawPrimary));

  if (driveFirst) {
    const pick = await pickDriveAccountForWrite(userId, size, { purpose: 'video_cache', allowScratchZone: true });
    if (pick.ok) {
      return { ok: true, providerName: 'gdrive', driveAccount: pick.account };
    }
  }

  for (const name of s3VcNames) {
    const inst = await getEnabledProviderForUser(userId, name, ['video_cache']);
    if (!inst) continue;
    const fits = await canFitVideoCacheS3WithEviction(userId, name, size, controls);
    if (fits) {
      await evictOldestVideoCacheObjects(userId, name, size);
      return { ok: true, providerName: name, provider: inst };
    }
  }

  if (!driveFirst && driveVcAccounts.length > 0) {
    const pick = await pickDriveAccountForWrite(userId, size, { purpose: 'video_cache', allowScratchZone: true });
    if (pick.ok) {
      return { ok: true, providerName: 'gdrive', driveAccount: pick.account };
    }
  }

  return {
    ok: false,
    reason:
      driveVcAccounts.length > 0 || s3VcNames.length > 0
        ? 'Video cache providers assigned the video_cache role are full or unavailable.'
        : 'No Cloud Service has "Video Cache (Fast-Start & Streaming)" enabled.',
  };
}

async function getS3CachedDocsForProvider(cacheCol, userId, providerName) {
  const userFilter = userId ? { user_id: String(userId) } : {};
  const providerQuery =
    providerName === 'filebase'
      ? { $or: [{ cloud_cache_provider: 'filebase' }, { filebase_object_key: { $exists: true, $ne: '' } }] }
      : { cloud_cache_provider: providerName, cloud_cache_key: { $exists: true, $ne: '' } };
  return cacheCol.find({ ...userFilter, ...providerQuery }).toArray();
}

export async function canFitS3WithLruEviction(userId, providerName, bytesNeeded = 0, controlsOverride = null) {
  const controls = controlsOverride || (userId ? await getUserProviderControlMap(userId) : {});
  const ctrl = controls?.[providerName];
  if (!ctrl || !ctrl.enabled || !ctrl.configured || ctrl.disconnected) return false;
  const maxQuota = Number(ctrl.budgetBytes || 0);
  if (maxQuota > 0 && bytesNeeded > maxQuota) return false;

  const cacheCol = await col('file_metadata_cache');
  const jobsCol = await col('delivery_jobs');
  const [docs, jobs] = await Promise.all([
    getS3CachedDocsForProvider(cacheCol, userId, providerName),
    jobsCol.find({ ...(userId ? { user_id: String(userId) } : {}), provider: providerName, status: { $in: ACTIVE_STAGING_STATUSES } }).toArray(),
  ]);
  const lruUsed = docs.reduce(
    (sum, d) => sum + Number(d.cloud_cache_size || d.filebase_size || d.size || 0),
    0
  );
  const stagingUsed = jobs.reduce((sum, j) => sum + Number(j.encrypted_size || 0), 0);
  const used = lruUsed + stagingUsed;
  if (!maxQuota || used + bytesNeeded <= maxQuota) return true;

  const evictableBytes = docs
    .filter((d) => getCloudCacheRole(d) === ctrl.mode && !d.pinned_important && d.on_agent !== false)
    .reduce((sum, d) => sum + Number(d.cloud_cache_size || d.filebase_size || d.size || 0), 0);
  return used - evictableBytes + bytesNeeded <= maxQuota;
}

/**
 * Evicts the least-recently-used (LRU) non-important cached objects from any S3 cloud provider
 * (`tigris`, `dbbyte`, `filebase`, `b2_emergency`) until `usedBytes + bytesNeeded <= budgetBytes`.
 */
export async function evictOldestS3CacheObjects(userId, providerName, bytesNeeded = 0) {
  const controls = userId ? await getUserProviderControlMap(userId) : null;
  const requiredMode = controls?.[providerName]?.mode;
  const inst = await getEnabledProviderForUser(
    userId,
    providerName,
    requiredMode ? [requiredMode] : null
  );
  if (!inst) return 0;
  const maxQuota = controls?.[providerName]?.budgetBytes || config.filebase.maxQuotaBytes;

  const cacheCol = await col('file_metadata_cache');
  const jobsCol = await col('delivery_jobs');
  const [docs, activeJobs] = await Promise.all([
    getS3CachedDocsForProvider(cacheCol, userId, providerName),
    jobsCol.find({ ...(userId ? { user_id: String(userId) } : {}), provider: providerName, status: { $in: ACTIVE_STAGING_STATUSES } }).toArray(),
  ]);
  let used =
    docs.reduce((sum, d) => sum + Number(d.cloud_cache_size || d.filebase_size || d.size || 0), 0) +
    activeJobs.reduce((sum, j) => sum + Number(j.encrypted_size || 0), 0);
  if (used + bytesNeeded <= maxQuota) return used;

  // For agent_retrieve role, clear at least 33% (30-35%) of budget when full
  const isRetrieveRole = controls?.[providerName]?.mode === 'agent_retrieve';
  const targetMaxUsed = isRetrieveRole
    ? Math.max(0, Math.min(maxQuota - bytesNeeded, Math.floor(maxQuota * 0.67)))
    : Math.max(0, maxQuota - bytesNeeded);

  const sorted = [...docs]
    .filter(
      (d) =>
        getCloudCacheRole(d) === requiredMode &&
        !d.pinned_important &&
        d.on_agent !== false
    )
    .sort((a, b) => {
      const ta = new Date(a.cloud_cache_last_accessed_at || a.filebase_last_accessed_at || a.cached_at || 0).getTime();
      const tb = new Date(b.cloud_cache_last_accessed_at || b.filebase_last_accessed_at || b.cached_at || 0).getTime();
      return ta - tb;
    });
  for (const doc of sorted) {
    if (used <= targetMaxUsed) break;
    const key = String(doc.cloud_cache_key || doc.filebase_object_key || '');
    const objBytes = Number(doc.cloud_cache_size || doc.filebase_size || doc.size || 0);
    if (key) {
      await inst.deleteObject(key);
    }
    const unsetFields = {
      cloud_cache_provider: '',
      cloud_cache_key: '',
      cloud_cache_role: '',
      cloud_cache_size: '',
      cloud_cache_last_accessed_at: '',
    };
    if (providerName === 'filebase') {
      Object.assign(unsetFields, { filebase_object_key: '', filebase_size: '', filebase_last_accessed_at: '' });
    }
    await cacheCol.updateOne(
      { id: doc.id },
      {
        $unset: unsetFields,
        $set: { storage_backend: doc.drive_file_id || doc.b2_head_key ? 'hybrid' : 'agent' },
      }
    );
    used = Math.max(0, used - objBytes);
  }
  return used;
}

/**
 * Evicts the least-recently-used (LRU) non-important objects from Filebase
 * until `usedBytes + bytesNeeded <= budgetBytes`.
 */
export async function evictOldestFilebaseObjects(userId, bytesNeeded = 0) {
  return evictOldestS3CacheObjects(userId, 'filebase', bytesNeeded);
}

const DEFAULT_AGENT_RETRIEVE_TTL_MS =
  Math.max(30, Number(process.env.AGENT_RETRIEVE_TTL_DAYS || 60)) * 24 * 60 * 60 * 1000;

/**
 * Deletes untouched (default 60 days) non-pinned files across all 'agent_retrieve'
 * Google Drive accounts and S3 providers.
 */
export async function pruneUntouchedAgentRetrieveCache(maxAgeMs = DEFAULT_AGENT_RETRIEVE_TTL_MS) {
  const driveRes = await pruneUntouchedAgentRetrieveDriveObjects(maxAgeMs);
  const effectiveMaxAge = Math.max(1, Number(maxAgeMs) || DEFAULT_AGENT_RETRIEVE_TTL_MS);
  const cutoffMs = Date.now() - effectiveMaxAge;

  const cfgCol = await col('cloud_provider_configs');
  const retrieveCfgs = await cfgCol.find({ mode: 'agent_retrieve', enabled: { $ne: false } }).toArray();
  let s3DeletedCount = 0;
  let s3FreedBytes = 0;

  if (retrieveCfgs.length > 0) {
    const cacheCol = await col('file_metadata_cache');
    for (const cfgDoc of retrieveCfgs) {
      const provName = cfgDoc.provider;
      const uid = cfgDoc.user_id;
      const inst = await getEnabledProviderForUser(uid, provName, ['agent_retrieve']);
      if (!inst) continue;
      const docs = await getS3CachedDocsForProvider(cacheCol, uid, provName);
      for (const doc of docs) {
        if (getCloudCacheRole(doc) !== 'agent_retrieve') continue;
        if (doc.pinned_important || doc.on_agent === false) continue;
        const lastTouch = new Date(
          doc.cloud_cache_last_accessed_at || doc.filebase_last_accessed_at || doc.cached_at || doc.updated_at || 0
        ).getTime();
        if (!Number.isFinite(lastTouch) || lastTouch >= cutoffMs) continue;
        const key = String(doc.cloud_cache_key || doc.filebase_object_key || '');
        const objBytes = Number(doc.cloud_cache_size || doc.filebase_size || doc.size || 0);
        if (key) {
          await inst.deleteObject(key).catch(() => {});
        }
        const unsetFields = { cloud_cache_provider: '', cloud_cache_key: '', cloud_cache_size: '', cloud_cache_last_accessed_at: '' };
        if (provName === 'filebase') {
          Object.assign(unsetFields, { filebase_object_key: '', filebase_size: '', filebase_last_accessed_at: '' });
        }
        await cacheCol.updateOne(
          { id: doc.id },
          {
            $unset: unsetFields,
            $set: { storage_backend: doc.drive_file_id || doc.b2_head_key ? 'hybrid' : 'agent' },
          }
        );
        s3DeletedCount += 1;
        s3FreedBytes += objBytes;
      }
    }
  }

  return {
    deletedCount: driveRes.deletedCount + s3DeletedCount,
    freedBytes: driveRes.freedBytes + s3FreedBytes,
  };
}

export async function getStagingUsageSummary(userId = null) {
  const jobsCol = await col('delivery_jobs');
  const usageCol = await col('storage_provider_usage');
  const cacheCol = await col('file_metadata_cache');

  const activeJobs = await jobsCol
    .find({ status: { $in: ACTIVE_STAGING_STATUSES } })
    .toArray();

  let tigrisActiveBytes = 0;
  let dbbyteActiveBytes = 0;
  let filebaseStagingBytes = 0;
  let b2EmergencyActiveBytes = 0;
  let gdriveStagingBytes = 0;
  let tigrisActiveCount = 0;
  let dbbyteActiveCount = 0;
  let filebaseStagingCount = 0;
  let b2EmergencyActiveCount = 0;
  let gdriveStagingCount = 0;

  for (const job of activeJobs) {
    const bytes = Number(job.encrypted_size || 0);
    if (job.provider === 'tigris') {
      tigrisActiveBytes += bytes;
      tigrisActiveCount += 1;
    } else if (job.provider === 'dbbyte') {
      dbbyteActiveBytes += bytes;
      dbbyteActiveCount += 1;
    } else if (job.provider === 'filebase') {
      filebaseStagingBytes += bytes;
      filebaseStagingCount += 1;
    } else if (job.provider === 'b2_emergency') {
      b2EmergencyActiveBytes += bytes;
      b2EmergencyActiveCount += 1;
    } else if (job.provider === 'gdrive') {
      gdriveStagingBytes += bytes;
      gdriveStagingCount += 1;
    }
  }

  const [tigrisDocs, dbbyteDocs, fbCachedDocs, b2LruDocs, vcTigrisDocs, vcDbbyteDocs, vcFbDocs, vcB2Docs] = await Promise.all([
    getS3CachedDocsForProvider(cacheCol, userId, 'tigris'),
    getS3CachedDocsForProvider(cacheCol, userId, 'dbbyte'),
    getS3CachedDocsForProvider(cacheCol, userId, 'filebase'),
    getS3CachedDocsForProvider(cacheCol, userId, 'b2_emergency'),
    getVideoCacheDocsForS3(cacheCol, userId, 'tigris'),
    getVideoCacheDocsForS3(cacheCol, userId, 'dbbyte'),
    getVideoCacheDocsForS3(cacheCol, userId, 'filebase'),
    getVideoCacheDocsForS3(cacheCol, userId, 'b2_emergency'),
  ]);
  const sumVc = (list) => list.reduce((sum, d) => sum + Number(d.video_cache_size || d.b2_head_size || 0), 0);
  const tigrisVideoBytes = sumVc(vcTigrisDocs);
  const dbbyteVideoBytes = sumVc(vcDbbyteDocs);
  const filebaseVideoBytes = sumVc(vcFbDocs);
  const b2VideoBytes = sumVc(vcB2Docs);

  const tigrisLruBytes = tigrisDocs.reduce((sum, d) => sum + Number(d.cloud_cache_size || d.size || 0), 0);
  const dbbyteLruBytes = dbbyteDocs.reduce((sum, d) => sum + Number(d.cloud_cache_size || d.size || 0), 0);
  const filebaseLruBytes = fbCachedDocs.reduce((sum, d) => sum + Number(d.filebase_size || d.cloud_cache_size || d.size || 0), 0);
  const b2LruBytes = b2LruDocs.reduce((sum, d) => sum + Number(d.cloud_cache_size || d.size || 0), 0);
  const filebaseTotalBytes = filebaseStagingBytes + filebaseLruBytes + filebaseVideoBytes;
  const tigrisTotalBytes = tigrisActiveBytes + tigrisLruBytes + tigrisVideoBytes;
  const dbbyteTotalBytes = dbbyteActiveBytes + dbbyteLruBytes + dbbyteVideoBytes;
  const b2EmergencyTotalBytes = b2EmergencyActiveBytes + b2LruBytes + b2VideoBytes;

  const b2CachedDocs = await cacheCol
    .find({
      ...(userId ? { user_id: String(userId) } : {}),
      $or: [
        { b2_object_key: { $exists: true, $ne: '' } },
        { b2_head_key: { $exists: true, $ne: '' } },
        { cloud_cache_provider: 'b2_emergency', cloud_cache_key: { $exists: true, $ne: '' } },
        { video_cache_provider: 'b2_emergency', video_cache_key: { $exists: true, $ne: '' } },
      ],
    })
    .toArray();
  const b2ObjectSizes = new Map();
  for (const d of b2CachedDocs) {
    if (d.b2_object_key) b2ObjectSizes.set(d.b2_object_key, Number(d.size || 0));
    if (d.b2_head_key) b2ObjectSizes.set(d.b2_head_key, Number(d.b2_head_size || 0));
    if (d.cloud_cache_provider === 'b2_emergency' && d.cloud_cache_key) {
      b2ObjectSizes.set(d.cloud_cache_key, Number(d.cloud_cache_size || d.size || 0));
    }
    if (d.video_cache_provider === 'b2_emergency' && d.video_cache_key) {
      b2ObjectSizes.set(d.video_cache_key, Number(d.video_cache_size || 0));
    }
  }
  const b2ActiveBytes = [...b2ObjectSizes.values()].reduce((sum, size) => sum + Math.max(0, size), 0);
  const b2HeadTailCount = b2CachedDocs.filter((d) =>
    Boolean(
      d.b2_head_key ||
        (d.video_cache_provider === 'b2_emergency' && d.video_cache_key)
    )
  ).length;
  const b2FullCount = b2CachedDocs.filter((d) => Boolean(d.b2_object_key)).length;
  const totalIndexedFiles = await cacheCol.countDocuments({});

  const m = currentMonth();
  const tigrisReq = (await usageCol.findOne({ id: `tigris:${m}` })) || { class_a_requests: 0, class_b_requests: 0 };
  const dbbyteReq = (await usageCol.findOne({ id: `dbbyte:${m}` })) || { class_a_requests: 0, class_b_requests: 0 };
  const filebaseReq = (await usageCol.findOne({ id: `filebase:${m}` })) || { class_a_requests: 0, class_b_requests: 0 };
  const b2Req = (await usageCol.findOne({ id: `b2_emergency:${m}` })) || { class_a_requests: 0, class_b_requests: 0 };

  const controls = await getUserProviderControlMap(userId);
  const tigrisBudget = controls.tigris.budgetBytes;
  const classALimit = config.tigris.classAMonthlyLimit;
  const classBLimit = config.tigris.classBMonthlyLimit;
  const dbbyteBudget = controls.dbbyte.budgetBytes;
  const filebaseBudget = controls.filebase.budgetBytes;
  const b2Budget = controls.b2_emergency.budgetBytes;

  const gdrivePool = userId
    ? await getUserDrivePoolStats(userId)
    : { accounts: [], totalLimitBytes: 0, totalPinnedBytes: 0, totalLruBytes: 0, totalFreeBytes: 0 };
  const userOAuthApp = userId ? await getUserGoogleOAuthApp(userId) : null;

  const warnings = [];
  if (tigrisActiveBytes >= tigrisBudget * 0.85 && controls.tigris.enabled) {
    warnings.push('Tigris staging pool is above 85% of free storage budget');
  }
  if ((tigrisReq.class_a_requests || 0) >= classALimit * 0.8 && controls.tigris.enabled) {
    warnings.push('Tigris Class A requests approaching monthly free limit');
  }
  if ((tigrisReq.class_b_requests || 0) >= classBLimit * 0.8 && controls.tigris.enabled) {
    warnings.push('Tigris Class B requests approaching monthly free limit');
  }

  const tigrisConfigured = controls.tigris.configured;
  const dbbyteConfigured = controls.dbbyte.configured;
  const filebaseConfigured = controls.filebase.configured;
  const b2Configured = controls.b2_emergency.configured;
  const gdriveEnabledAccounts = gdrivePool.accounts.filter((a) => a.enabled && a.mode !== 'disabled');

  const videoCacheAllowed =
    gdriveEnabledAccounts.some((a) => a.mode === 'video_cache') ||
    ['tigris', 'dbbyte', 'filebase', 'b2_emergency'].some(
      (n) => controls[n].enabled && controls[n].configured && controls[n].mode === 'video_cache'
    );

  const hasLruCacheProvider =
    gdriveEnabledAccounts.some((a) => a.mode === 'lru_cache') ||
    ['tigris', 'dbbyte', 'filebase', 'b2_emergency'].some(
      (n) => controls[n].enabled && controls[n].configured && controls[n].mode === 'lru_cache'
    );

  const primaryProvider = await getPrimaryStagingProvider();
  const zeroRenderOnlineUploads = await getZeroRenderOnlineUploads();
  const s3Candidates = ['tigris', 'dbbyte', 'filebase'].sort(
    (a, b) => controls[a].priority - controls[b].priority
  );
  const hasCapacity = (name) => {
    if (name === 'gdrive') {
      return gdriveEnabledAccounts.some((a) => a.mode === 'staging');
    }
    const ctrl = controls[name];
    if (!ctrl || !ctrl.enabled || !ctrl.configured || ctrl.mode !== 'staging') {
      return false;
    }
    if (name === 'tigris') return tigrisTotalBytes < tigrisBudget;
    if (name === 'dbbyte') return dbbyteTotalBytes < dbbyteBudget;
    if (name === 'filebase') return filebaseTotalBytes < filebaseBudget;
    return false;
  };

  let nextOfflineProvider = null;
  if (primaryProvider === 'gdrive' && hasCapacity('gdrive')) {
    nextOfflineProvider = 'gdrive';
  } else if (hasCapacity(primaryProvider)) {
    nextOfflineProvider = primaryProvider;
  } else {
    if (hasCapacity('gdrive')) {
      nextOfflineProvider = 'gdrive';
    } else {
      nextOfflineProvider = s3Candidates.find((name) => hasCapacity(name)) || null;
    }
  }
  if (
    !nextOfflineProvider &&
    controls.b2_emergency.enabled &&
    controls.b2_emergency.mode === 'emergency' &&
    (config.staging.enableB2OfflineSharingFallback || controls.b2_emergency.hasCustomCredentials) &&
    b2Configured
  ) {
    nextOfflineProvider = 'b2_emergency';
  }

  return {
    gdrive: {
      oauthConfigured: isGoogleOAuthAvailable() || Boolean(userOAuthApp?.clientId),
      hasUserOAuthApp: Boolean(userOAuthApp?.clientId),
      redirectUri: userOAuthApp?.redirectUri || config.googleDrive.redirectUri || '',
      accountCount: gdrivePool.accounts.length,
      activeAccountCount: gdriveEnabledAccounts.length,
      stagingBytes: gdriveStagingBytes,
      stagingJobs: gdriveStagingCount,
      totalLimitBytes: gdrivePool.totalLimitBytes,
      totalPinnedBytes: gdrivePool.totalPinnedBytes,
      totalLruBytes: gdrivePool.totalLruBytes,
      totalFreeBytes: gdrivePool.totalFreeBytes,
      accounts: gdrivePool.accounts.map(({ _doc, ...rest }) => rest),
    },
    tigris: {
      configured: tigrisConfigured,
      enabled: controls.tigris.enabled,
      mode: controls.tigris.mode,
      priority: controls.tigris.priority,
      activeBytes: tigrisTotalBytes,
      lruBytes: tigrisLruBytes,
      stagingBytes: tigrisActiveBytes,
      videoCacheBytes: tigrisVideoBytes,
      videoCacheCount: vcTigrisDocs.length,
      activeJobs: tigrisActiveCount,
      budgetBytes: tigrisBudget,
      remainingBytes: Math.max(0, tigrisBudget - tigrisTotalBytes),
      classARequests: tigrisReq.class_a_requests || 0,
      classALimit,
      classBRequests: tigrisReq.class_b_requests || 0,
      classBLimit,
    },
    dbbyte: {
      configured: dbbyteConfigured,
      enabled: controls.dbbyte.enabled,
      mode: controls.dbbyte.mode,
      priority: controls.dbbyte.priority,
      activeBytes: dbbyteTotalBytes,
      lruBytes: dbbyteLruBytes,
      stagingBytes: dbbyteActiveBytes,
      videoCacheBytes: dbbyteVideoBytes,
      videoCacheCount: vcDbbyteDocs.length,
      activeJobs: dbbyteActiveCount,
      budgetBytes: dbbyteBudget,
      remainingBytes: Math.max(0, dbbyteBudget - dbbyteTotalBytes),
      classARequests: dbbyteReq.class_a_requests || 0,
      classALimit: config.dbbyte.classAMonthlyLimit,
      classBRequests: dbbyteReq.class_b_requests || 0,
      classBLimit: config.dbbyte.classBMonthlyLimit,
    },
    filebase: {
      configured: filebaseConfigured,
      enabled: controls.filebase.enabled,
      mode: controls.filebase.mode,
      priority: controls.filebase.priority,
      activeBytes: filebaseTotalBytes,
      lruBytes: filebaseLruBytes,
      stagingBytes: filebaseStagingBytes,
      videoCacheBytes: filebaseVideoBytes,
      videoCacheCount: vcFbDocs.length,
      cachedObjects: fbCachedDocs.length,
      activeJobs: filebaseStagingCount,
      budgetBytes: filebaseBudget,
      remainingBytes: Math.max(0, filebaseBudget - filebaseTotalBytes),
      classARequests: filebaseReq.class_a_requests || 0,
      classBRequests: filebaseReq.class_b_requests || 0,
    },
    b2: {
      configured: b2Configured,
      activeBytes: b2ActiveBytes,
      headTailCount: b2HeadTailCount,
      fullObjectCount: b2FullCount,
      budgetBytes: b2Budget,
      remainingBytes: Math.max(0, b2Budget - b2ActiveBytes),
    },
    b2EmergencyFallback: {
      enabled: controls.b2_emergency.enabled && (config.staging.enableB2OfflineSharingFallback || controls.b2_emergency.hasCustomCredentials),
      configured: b2Configured,
      mode: controls.b2_emergency.mode,
      priority: controls.b2_emergency.priority,
      activeBytes: b2EmergencyTotalBytes,
      lruBytes: b2LruBytes,
      stagingBytes: b2EmergencyActiveBytes,
      videoCacheBytes: b2VideoBytes,
      videoCacheCount: vcB2Docs.length,
      activeJobs: b2EmergencyActiveCount,
      dailyEgressBudgetBytes: config.staging.b2EmergencyDailyEgressBudgetBytes,
      classARequests: b2Req.class_a_requests || 0,
      classBRequests: b2Req.class_b_requests || 0,
    },
    providerControls: controls,
    routing: {
      primaryProvider,
      zeroRenderOnlineUploads,
      hasLruCacheProvider,
      videoCacheAllowed,
      nextOfflineProvider,
      totalIndexedFiles,
      month: m,
    },
    warnings,
  };
}

/**
 * Selects the staging provider across connected Google Drives + Tigris + DBByte + Filebase + B2
 * while honoring user enable/disable, custom roles, priority order, and capacity limits.
 */
export async function selectStagingProvider({
  userId = null,
  encryptedSize,
  destOnline,
  allowEmergencyFallback = false,
  purpose = 'staging',
}) {
  const size = Math.max(0, Number(encryptedSize) || 0);
  const summary = await getStagingUsageSummary(userId);
  const controls = summary.providerControls;
  const rawPrimary = summary.routing?.primaryProvider || 'tigris';

  // Strict permission filtering: each task can only use providers assigned its matching role.
  const s3CandidatesAll = ['tigris', 'dbbyte', 'filebase', 'b2_emergency'];
  const roleByPurpose = {
    staging: ['staging'],
    important: ['important_only'],
    agent_retrieve: ['agent_retrieve'],
    cache: ['lru_cache'],
    thumbnails: ['lru_cache'],
    video_cache: ['video_cache', 'lru_cache'],
    drop: ['drop'],
  };
  const allowedModes = roleByPurpose[purpose];
  if (!allowedModes) {
    return {
      ok: false,
      providerName: null,
      provider: null,
      waitingStatus: 'WAITING_FOR_STORAGE',
      reason: `Unsupported storage task purpose: ${purpose}`,
    };
  }
  const requiredMode = allowedModes[0];

  const s3Names = s3CandidatesAll.filter((name) => {
    const ctrl = controls[name];
    if (!ctrl || !ctrl.enabled || !ctrl.configured || ctrl.disconnected) return false;
    return allowedModes.includes(ctrl.mode);
  });

  s3Names.sort((a, b) => {
    if (a === rawPrimary) return -1;
    if (b === rawPrimary) return 1;
    return controls[a].priority - controls[b].priority;
  });

  const labels = { tigris: 'Tigris', dbbyte: 'DBByte', filebase: 'Filebase', b2_emergency: 'Backblaze B2' };
  const evalS3Candidate = async (name) => {
    const inst = buildProviderFromCreds(name, controls[name].credentials || null);
    const stats = summary[name] || { budgetBytes: controls[name].budgetBytes, remainingBytes: controls[name].budgetBytes, classARequests: 0, classALimit: 0, classBRequests: 0, classBLimit: 0 };
    const exceedsBudget = size > stats.budgetBytes;
    const isLru = ['lru_cache', 'agent_retrieve', 'video_cache'].includes(controls[name].mode);
    const fitsRemaining = isLru
      ? await canFitS3WithLruEviction(userId, name, size, controls)
      : size <= stats.remainingBytes;
    const withinRequests =
      !stats.classALimit || (stats.classARequests < stats.classALimit && stats.classBRequests < stats.classBLimit);
    const ok = Boolean(inst?.isConfigured()) && !exceedsBudget && fitsRemaining && withinRequests;
    const reason = !inst?.isConfigured()
      ? `${labels[name]} is not configured`
      : exceedsBudget
      ? `File exceeds ${labels[name]} free storage allowance`
      : !fitsRemaining
      ? `${labels[name]} cloud pool is full of protected files`
      : `${labels[name]} monthly free request budget reached`;
    return { ok, inst, exceedsBudget, reason };
  };

  // Dedicated 'important_only' & 'cache' pools strictly enforce role isolation and unified priority across S3 + Drive.
  if (purpose !== 'staging') {
    const gdriveRoleAccounts = (summary.gdrive?.accounts || []).filter((a) => {
      return a.enabled && a.status !== 'reauth_required' && allowedModes.includes(a.mode);
    });
    const s3PriorityPoolNames = s3Names;

    const roleCandidates = s3PriorityPoolNames.map((name) => ({
      kind: 's3',
      name,
      priority: Number(controls[name]?.priority ?? 5),
      isPrimary: name === rawPrimary,
    }));
    if (userId && gdriveRoleAccounts.length > 0) {
      roleCandidates.push({
        kind: 'gdrive',
        name: 'gdrive',
        priority: Math.min(...gdriveRoleAccounts.map((a) => Number(a.priority ?? 5))),
        isPrimary: rawPrimary === 'gdrive',
      });
    }
    roleCandidates.sort((a, b) => {
      if (a.priority !== b.priority) return a.priority - b.priority;
      if (a.isPrimary !== b.isPrimary) return a.isPrimary ? -1 : 1;
      return 0;
    });

    let firstRoleReason = '';
    let allRoleExceeded = true;
    for (const cand of roleCandidates) {
      if (cand.kind === 'gdrive') {
        const pick = await pickDriveAccountForWrite(userId, size, {
          purpose,
        });
        if (pick.ok) {
          return {
            ok: true,
            providerName: 'gdrive',
            driveAccount: pick.account,
            evictedCount: pick.evictedCount,
            freedBytes: pick.freedBytes,
            reason:
              pick.evictedCount > 0
                ? `Google Drive (${pick.account.email}) selected after evicting ${pick.evictedCount} LRU file(s)`
                : `Google Drive (${pick.account.email}) selected`,
          };
        }
        allRoleExceeded = false;
        if (!firstRoleReason) firstRoleReason = pick.reason || 'Google Drive role pool full';
        continue;
      }
      const res = await evalS3Candidate(cand.name);
      if (!firstRoleReason) firstRoleReason = res.reason;
      if (!res.exceedsBudget) allRoleExceeded = false;
      if (res.ok) {
        return {
          ok: true,
          providerName: cand.name,
          provider: res.inst,
          reason: `${labels[cand.name]} ${requiredMode} role selected`,
        };
      }
    }

    return {
      ok: false,
      providerName: null,
      provider: null,
      waitingStatus: 'WAITING_FOR_STORAGE',
      reason:
        firstRoleReason ||
        `No cloud storage provider assigned the ${requiredMode} role is available`,
      exceedsFreeAllowance: roleCandidates.length > 0 && allRoleExceeded,
    };
  }

  // Normal Client -> Agent staging uses only providers assigned the staging role.
  const gdriveStagingAccounts = (summary.gdrive?.accounts || []).filter(
    (a) => a.enabled && a.status !== 'reauth_required' && a.mode === 'staging'
  );
  const stagingCandidates = s3Names.map((name) => ({
    kind: 's3',
    name,
    roleRank: 0,
    priority: Number(controls[name]?.priority ?? 5),
    isPrimary: name === rawPrimary,
  }));
  if (userId && gdriveStagingAccounts.length > 0) {
    stagingCandidates.push({
      kind: 'gdrive',
      name: 'gdrive',
      roleRank: 0,
      priority: Math.min(...gdriveStagingAccounts.map((a) => Number(a.priority ?? 5))),
      isPrimary: rawPrimary === 'gdrive',
    });
  }
  stagingCandidates.sort((a, b) => {
    if (a.roleRank !== b.roleRank) return a.roleRank - b.roleRank;
    if (a.priority !== b.priority) return a.priority - b.priority;
    if (a.isPrimary !== b.isPrimary) return a.isPrimary ? -1 : 1;
    return 0;
  });

  const hasEnabledDriveNonStaging = (summary.gdrive?.accounts || []).some(
    (a) => a.enabled && a.status !== 'reauth_required' && a.mode !== 'staging' && a.mode !== 'disabled'
  );
  let firstReason = hasEnabledDriveNonStaging
    ? 'No cloud storage provider is assigned the Staging role (set Google Drive or another provider to Staging)'
    : 'No cloud storage provider enabled';
  let allExceeded = s3Names.length > 0;
  for (let i = 0; i < stagingCandidates.length; i++) {
    const cand = stagingCandidates[i];
    if (cand.kind === 'gdrive') {
      const pick = await pickDriveAccountForWrite(userId, size, {
        purpose: 'staging',
        allowScratchZone: purpose === 'scratch',
      });
      if (pick.ok) {
        return {
          ok: true,
          providerName: 'gdrive',
          driveAccount: pick.account,
          evictedCount: pick.evictedCount,
          freedBytes: pick.freedBytes,
          reason:
            pick.evictedCount > 0
              ? `Google Drive (${pick.account.email}) selected after evicting ${pick.evictedCount} LRU file(s)`
              : `Google Drive (${pick.account.email}) selected`,
        };
      }
      allExceeded = false;
      if (i === 0 && pick.reason) firstReason = pick.reason;
      continue;
    }
    const res = await evalS3Candidate(cand.name);
    if (i === 0) firstReason = res.reason;
    if (!res.exceedsBudget) allExceeded = false;
    if (res.ok) {
      return {
        ok: true,
        providerName: cand.name,
        provider: res.inst,
        reason: i === 0 ? `Primary ${labels[cand.name]} staging selected` : `${labels[cand.name]} overflow staging selected (${firstReason})`,
        fallbackReason: i === 0 ? null : firstReason,
      };
    }
  }

  // Emergency B2 is a separate, explicit role and is only valid for ordinary staging fallback.
  const b2Ctrl = controls.b2_emergency;
  const b2Inst = buildProviderFromCreds('b2_emergency', b2Ctrl.credentials || null);
  const b2Allowed =
    purpose === 'staging' &&
    b2Ctrl.enabled &&
    b2Ctrl.configured &&
    b2Ctrl.mode === 'emergency' &&
    (config.staging.enableB2OfflineSharingFallback || b2Ctrl.hasCustomCredentials);
  if (
    b2Allowed &&
    allowEmergencyFallback &&
    !destOnline &&
    b2Inst.isEnabled() &&
    size <= config.staging.b2EmergencyDailyEgressBudgetBytes
  ) {
    return {
      ok: true,
      providerName: 'b2_emergency',
      provider: b2Inst,
      reason: `Emergency B2 offline-sharing fallback triggered (${firstReason})`,
      fallbackReason: firstReason,
    };
  }

  return {
    ok: false,
    providerName: null,
    provider: null,
    waitingStatus: 'WAITING_FOR_STORAGE',
    reason: firstReason,
    exceedsFreeAllowance: s3Names.length > 0 && allExceeded,
  };
}

/**
 * Checks whether the user configured dedicated 'important_only' cloud role(s),
 * and whether a file doc is already stored in one of those dedicated Important targets.
 */
export async function isDocInDedicatedImportantStorage(userId, doc) {
  const summary = await getStagingUsageSummary(userId);
  const controls = summary.providerControls;
  const dedicatedS3 = new Set(
    ['tigris', 'dbbyte', 'filebase', 'b2_emergency'].filter((name) => {
      const c = controls[name];
      return c && c.enabled && c.configured && !c.disconnected && c.mode === 'important_only';
    })
  );
  const dedicatedDriveIds = new Set(
    (summary.gdrive?.accounts || [])
      .filter((a) => a.enabled && a.status !== 'reauth_required' && a.mode === 'important_only')
      .map((a) => a.id)
  );
  const hasDedicatedImportant = dedicatedS3.size > 0 || dedicatedDriveIds.size > 0;
  if (!hasDedicatedImportant || !doc) {
    return { hasDedicatedImportant, inDedicatedImportant: false };
  }
  const s3Prov = doc.cloud_cache_provider || (doc.filebase_object_key ? 'filebase' : '');
  const inS3Important = Boolean(
    (doc.cloud_cache_key || doc.filebase_object_key) &&
      s3Prov &&
      dedicatedS3.has(s3Prov) &&
      getCloudCacheRole(doc) === 'important_only'
  );
  const inDriveImportant = Boolean(
    doc.drive_file_id &&
      doc.drive_account_id &&
      dedicatedDriveIds.has(doc.drive_account_id) &&
      (doc.cloud_cache_role === 'important_only' || (!doc.cloud_cache_role && doc.pinned_important))
  );
  return {
    hasDedicatedImportant,
    inDedicatedImportant: inS3Important || inDriveImportant,
  };
}

/**
 * Checks whether a cached file already resides in an enabled Cloud LRU ('lru_cache')
 * provider or Google Drive account. Files only residing in 'agent_retrieve' or 'staging'
 * return false so Save to Cloud LRU / Pin Important still copies them to the durable role.
 */
export async function isDocInCloudLruStorage(userId, doc) {
  if (!doc) return false;
  const summary = await getStagingUsageSummary(userId);
  const controls = summary.providerControls;
  const lruS3 = new Set(
    ['tigris', 'dbbyte', 'filebase', 'b2_emergency'].filter((name) => {
      const c = controls[name];
      return c && c.enabled && c.configured && !c.disconnected && c.mode === 'lru_cache';
    })
  );
  const lruDriveIds = new Set(
    (summary.gdrive?.accounts || [])
      .filter((a) => a.enabled && a.status !== 'reauth_required' && a.mode === 'lru_cache')
      .map((a) => a.id)
  );
  const s3Prov = doc.cloud_cache_provider || (doc.filebase_object_key ? 'filebase' : '');
  const inS3Lru = Boolean(
    (doc.cloud_cache_key || doc.filebase_object_key) &&
      s3Prov &&
      lruS3.has(s3Prov) &&
      getCloudCacheRole(doc) === 'lru_cache'
  );
  const inDriveLru = Boolean(
    doc.drive_file_id &&
      doc.drive_account_id &&
      lruDriveIds.has(doc.drive_account_id) &&
      (doc.cloud_cache_role === 'lru_cache' || (!doc.cloud_cache_role && !doc.pinned_important))
  );
  return inS3Lru || inDriveLru;
}

/**
 * Selects the target cloud ONLY from services the user explicitly permitted for:
 *  - 'cache' (Save to Cloud LRU): strictly uses 'lru_cache' role
 *  - 'important' (Pin Important): uses only the 'important_only' role.
 */
export async function selectCloudTargetForPurpose({ userId, encryptedSize = 0, purpose = 'cache' }) {
  const summary = await getStagingUsageSummary(userId);
  const controls = summary.providerControls;
  const rawPrimary = summary.routing?.primaryProvider || 'tigris';
  const size = Math.max(0, Number(encryptedSize) || 0);

  const roleByPurpose = {
    important: 'important_only',
    agent_retrieve: 'agent_retrieve',
    cache: 'lru_cache',
  };
  const requiredMode = roleByPurpose[purpose];
  if (!requiredMode) {
    return { ok: false, reason: `Unsupported storage task purpose: ${purpose}` };
  }
  const s3NamesAll = ['tigris', 'dbbyte', 'filebase', 'b2_emergency'];
  const eligibleS3 = s3NamesAll.filter((name) => {
    const c = controls[name];
    return c && c.enabled && c.configured && !c.disconnected && c.mode === requiredMode;
  });
  eligibleS3.sort((a, b) => {
    if (a === rawPrimary) return -1;
    if (b === rawPrimary) return 1;
    return controls[a].priority - controls[b].priority;
  });

  const gdriveEligibleAccounts = (summary.gdrive?.accounts || []).filter(
    (a) => a.enabled && a.status !== 'reauth_required' && a.mode === requiredMode
  );

  // Order S3 providers and Google Drive pool by explicit user priority (lowest number first),
  // using primaryProvider only as a tie-breaker when priorities match.
  const candidates = eligibleS3.map((name) => ({
    kind: 's3',
    name,
    priority: Number(controls[name]?.priority ?? 5),
    isPrimary: name === rawPrimary,
  }));
  if (gdriveEligibleAccounts.length > 0) {
    candidates.push({
      kind: 'gdrive',
      name: 'gdrive',
      priority: Math.min(...gdriveEligibleAccounts.map((a) => Number(a.priority ?? 5))),
      isPrimary: rawPrimary === 'gdrive',
    });
  }
  candidates.sort((a, b) => {
    if (a.priority !== b.priority) return a.priority - b.priority;
    if (a.isPrimary !== b.isPrimary) return a.isPrimary ? -1 : 1;
    return 0;
  });

  for (const cand of candidates) {
    if (cand.kind === 'gdrive') {
      const pick = await pickDriveAccountForWrite(userId, size, {
        purpose,
        allowScratchZone: true,
      });
      if (pick.ok) {
        return { ok: true, providerName: 'gdrive', driveAccount: pick.account, reason: `Google Drive (${pick.account.email})` };
      }
      continue;
    }
    const inst = await getEnabledProviderForUser(userId, cand.name, [requiredMode]);
    if (!inst) continue;
    const fits = await canFitS3WithLruEviction(userId, cand.name, size, controls);
    if (!fits) continue;
    return { ok: true, providerName: cand.name, provider: inst, reason: `${cand.name} (${controls[cand.name].mode})` };
  }

  return {
    ok: false,
    reason:
      purpose === 'important'
        ? 'No available Cloud Service is assigned the "Save Important / Pinned Only" role.'
        : purpose === 'agent_retrieve'
        ? 'No available Cloud Service is assigned the "Agent Retrieve" role.'
        : 'No available Cloud Service is assigned the "Keep in Cloud + Auto LRU" role.',
  };
}

async function resolveAgentRetrievePlan({
  userId,
  encryptedSize = 0,
  isImportant = false,
  dryRun = true,
}) {
  const summary = await getStagingUsageSummary(userId);
  const controls = summary.providerControls;
  const rawPrimary = summary.routing?.primaryProvider || 'tigris';
  const size = Math.max(0, Number(encryptedSize) || 0);
  const s3NamesAll = ['tigris', 'dbbyte', 'filebase', 'b2_emergency'];
  const labels = { tigris: 'Tigris', dbbyte: 'DBByte', filebase: 'Filebase', b2_emergency: 'Backblaze B2' };

  const requiredMode = isImportant ? 'important_only' : 'agent_retrieve';
  const s3Modes = [requiredMode];

  const s3Candidates = s3NamesAll
    .filter((n) => {
      const c = controls[n];
      return c && c.enabled && c.configured && !c.disconnected && s3Modes.includes(c.mode);
    })
    .sort((a, b) => {
      if (a === rawPrimary) return -1;
      if (b === rawPrimary) return 1;
      return controls[a].priority - controls[b].priority;
    });

  const drivePurpose = isImportant ? 'important' : 'agent_retrieve';
  const driveEligibleAccounts = (summary.gdrive?.accounts || []).filter((a) => {
    return a.enabled && a.status !== 'reauth_required' && a.mode === requiredMode;
  });

  const tryDrive = async () => {
    if (driveEligibleAccounts.length === 0) return null;
    if (dryRun) {
      const ok = await canPickDriveAccountForWrite(userId, size, {
        purpose: drivePurpose,
        allowScratchZone: true,
      });
      if (!ok) return null;
      const topAcc = driveEligibleAccounts[0];
      return {
        ok: true,
        providerName: 'gdrive',
        driveAccount: topAcc,
        role: topAcc.mode,
        accountLabel: topAcc.email || topAcc.label || 'Google Drive',
      };
    }
    const pick = await pickDriveAccountForWrite(userId, size, {
      purpose: drivePurpose,
      allowScratchZone: true,
    });
    if (!pick.ok) return null;
    return {
      ok: true,
      providerName: 'gdrive',
      driveAccount: pick.account,
      role: pick.account.mode,
      accountLabel: pick.account.email || pick.account.label || 'Google Drive',
    };
  };

  const trySingleS3 = async (name) => {
    const ctrl = controls[name];
    const stats = summary[name] || { budgetBytes: ctrl.budgetBytes, remainingBytes: ctrl.budgetBytes };
    if (size > stats.budgetBytes) return null;
    const isLru = ['lru_cache', 'agent_retrieve', 'video_cache'].includes(ctrl.mode);
    const fits = isLru
      ? await canFitS3WithLruEviction(userId, name, size, controls)
      : size <= stats.remainingBytes;
    if (!fits) return null;
    const inst = await getEnabledProviderForUser(userId, name, [requiredMode]);
    if (!inst || !inst.isConfigured()) return null;
    return {
      ok: true,
      providerName: name,
      provider: inst,
      ctrl,
      role: ctrl.mode,
      accountLabel: labels[name] || name,
    };
  };

  const retrieveCandidates = s3Candidates.map((name) => ({
    kind: 's3',
    name,
    priority: Number(controls[name]?.priority ?? 5),
    isPrimary: name === rawPrimary,
  }));
  if (driveEligibleAccounts.length > 0) {
    retrieveCandidates.push({
      kind: 'gdrive',
      name: 'gdrive',
      priority: Math.min(...driveEligibleAccounts.map((a) => Number(a.priority ?? 5))),
      isPrimary: rawPrimary === 'gdrive',
    });
  }
  retrieveCandidates.sort((a, b) => {
    if (a.priority !== b.priority) return a.priority - b.priority;
    if (a.isPrimary !== b.isPrimary) return a.isPrimary ? -1 : 1;
    return 0;
  });

  for (const cand of retrieveCandidates) {
    const hit = cand.kind === 'gdrive' ? await tryDrive() : await trySingleS3(cand.name);
    if (hit) return hit;
  }

  return {
    ok: false,
    reason: `No enabled Google Drive or Cloud provider assigned the ${requiredMode} role has enough space`,
  };
}

export async function canStageAgentRetrieve(userId, encryptedSize = 0, options = {}) {
  const res = await resolveAgentRetrievePlan({ ...options, userId, encryptedSize, dryRun: true });
  return res;
}

export async function selectAgentRetrieveTarget({ userId, encryptedSize = 0, isImportant = false }) {
  return resolveAgentRetrievePlan({ userId, encryptedSize, isImportant, dryRun: false });
}
