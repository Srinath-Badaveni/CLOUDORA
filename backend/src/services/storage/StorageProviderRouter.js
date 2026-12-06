import { config } from '../../config.js';
import { col } from '../../db/mongo.js';
import { BackblazeB2EmergencyProvider } from './BackblazeB2EmergencyProvider.js';
import { DbbyteStorageProvider } from './DbbyteStorageProvider.js';
import { FilebaseStorageProvider } from './FilebaseStorageProvider.js';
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

function currentMonth() {
  const d = new Date();
  return `${d.getUTCFullYear()}-${String(d.getUTCMonth() + 1).padStart(2, '0')}`;
}

export async function getPrimaryStagingProvider() {
  const usageCol = await col('storage_provider_usage');
  const doc = await usageCol.findOne({ id: 'routing:config' });
  const p = doc?.primary_staging_provider;
  if (p === 'dbbyte' || p === 'filebase') return p;
  return 'tigris';
}

export async function setPrimaryStagingProvider(provider) {
  const normalized =
    provider === 'dbbyte' || provider === 'filebase' || provider === 'tigris' ? provider : null;
  if (!normalized) {
    throw new Error('primaryProvider must be "tigris", "dbbyte", or "filebase"');
  }
  const usageCol = await col('storage_provider_usage');
  await usageCol.updateOne(
    { id: 'routing:config' },
    { $set: { id: 'routing:config', primary_staging_provider: normalized, updated_at: new Date() } },
    { upsert: true }
  );
  return normalized;
}

/**
 * Evicts the least-recently-used (LRU) long-term cached objects from Filebase
 * until `usedBytes + bytesNeeded <= config.filebase.maxQuotaBytes`.
 */
export async function evictOldestFilebaseObjects(userId, bytesNeeded = 0) {
  const fb = new FilebaseStorageProvider();
  if (!fb.isConfigured()) return 0;
  const cacheCol = await col('file_metadata_cache');
  const docs = await cacheCol
    .find({ user_id: userId, filebase_object_key: { $exists: true, $ne: '' } })
    .toArray();
  let used = docs.reduce((sum, d) => sum + Number(d.filebase_size || d.size || 0), 0);
  if (used + bytesNeeded <= config.filebase.maxQuotaBytes) {
    return used;
  }
  const sorted = [...docs].sort((a, b) => {
    const ta = new Date(a.filebase_last_accessed_at || a.cached_at || 0).getTime();
    const tb = new Date(b.filebase_last_accessed_at || b.cached_at || 0).getTime();
    return ta - tb;
  });
  for (const doc of sorted) {
    if (used + bytesNeeded <= config.filebase.maxQuotaBytes) break;
    const key = String(doc.filebase_object_key || '');
    const objBytes = Number(doc.filebase_size || doc.size || 0);
    if (key) {
      await fb.deleteObject(key);
    }
    await cacheCol.updateOne(
      { id: doc.id },
      {
        $unset: { filebase_object_key: '', filebase_size: '', filebase_last_accessed_at: '' },
        $set: { storage_backend: doc.b2_head_key ? 'hybrid' : 'agent' },
      }
    );
    used = Math.max(0, used - objBytes);
  }
  return used;
}

export async function getStagingUsageSummary() {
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
  let tigrisActiveCount = 0;
  let dbbyteActiveCount = 0;
  let filebaseStagingCount = 0;
  let b2EmergencyActiveCount = 0;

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
    }
  }

  const fbCachedDocs = await cacheCol
    .find({ filebase_object_key: { $exists: true, $ne: '' } })
    .toArray();
  const filebaseLruBytes = fbCachedDocs.reduce((sum, d) => sum + Number(d.filebase_size || d.size || 0), 0);
  const filebaseTotalBytes = filebaseStagingBytes + filebaseLruBytes;

  const b2CachedDocs = await cacheCol
    .find({ $or: [{ storage_backend: 'b2' }, { b2_head_key: { $exists: true, $ne: '' } }] })
    .toArray();
  const b2ActiveBytes = b2CachedDocs.reduce(
    (sum, d) => sum + (d.storage_backend === 'b2' ? Number(d.size || 0) : 0) + Number(d.b2_head_size || 0),
    0
  );
  const b2HeadTailCount = b2CachedDocs.filter((d) => Boolean(d.b2_head_key)).length;
  const b2FullCount = b2CachedDocs.filter((d) => d.storage_backend === 'b2').length;
  const totalIndexedFiles = await cacheCol.countDocuments({});

  const m = currentMonth();
  const tigrisReq = (await usageCol.findOne({ id: `tigris:${m}` })) || { class_a_requests: 0, class_b_requests: 0 };
  const dbbyteReq = (await usageCol.findOne({ id: `dbbyte:${m}` })) || { class_a_requests: 0, class_b_requests: 0 };
  const filebaseReq = (await usageCol.findOne({ id: `filebase:${m}` })) || { class_a_requests: 0, class_b_requests: 0 };
  const b2Req = (await usageCol.findOne({ id: `b2_emergency:${m}` })) || { class_a_requests: 0, class_b_requests: 0 };

  const tigrisBudget = config.tigris.freeStorageBudgetBytes;
  const classALimit = config.tigris.classAMonthlyLimit;
  const classBLimit = config.tigris.classBMonthlyLimit;
  const dbbyteBudget = config.dbbyte.freeStorageBudgetBytes;
  const filebaseBudget = config.filebase.maxQuotaBytes;

  const warnings = [];
  if (tigrisActiveBytes >= tigrisBudget * 0.85) {
    warnings.push('Tigris staging pool is above 85% of free storage budget');
  }
  if ((tigrisReq.class_a_requests || 0) >= classALimit * 0.8) {
    warnings.push('Tigris Class A requests approaching monthly free limit');
  }
  if ((tigrisReq.class_b_requests || 0) >= classBLimit * 0.8) {
    warnings.push('Tigris Class B requests approaching monthly free limit');
  }

  const tigrisConfigured = new TigrisStorageProvider().isConfigured();
  const dbbyteConfigured = new DbbyteStorageProvider().isConfigured();
  const filebaseConfigured = new FilebaseStorageProvider().isConfigured();
  const b2Configured = new BackblazeB2EmergencyProvider().isConfigured();
  const b2Budget = config.b2.maxQuotaBytes;

  const primaryProvider = await getPrimaryStagingProvider();
  const tierOrder =
    primaryProvider === 'dbbyte'
      ? ['dbbyte', 'tigris', 'filebase']
      : primaryProvider === 'filebase'
      ? ['filebase', 'tigris', 'dbbyte']
      : ['tigris', 'dbbyte', 'filebase'];

  const hasCapacity = (name) => {
    if (name === 'tigris') return tigrisConfigured && tigrisActiveBytes < tigrisBudget;
    if (name === 'dbbyte') return dbbyteConfigured && dbbyteActiveBytes < dbbyteBudget;
    if (name === 'filebase') return filebaseConfigured && filebaseTotalBytes < filebaseBudget;
    return false;
  };

  let nextOfflineProvider = tierOrder.find((name) => hasCapacity(name)) || null;
  if (!nextOfflineProvider && config.staging.enableB2OfflineSharingFallback && b2Configured) {
    nextOfflineProvider = 'b2_emergency';
  }

  return {
    tigris: {
      configured: tigrisConfigured,
      activeBytes: tigrisActiveBytes,
      activeJobs: tigrisActiveCount,
      budgetBytes: tigrisBudget,
      remainingBytes: Math.max(0, tigrisBudget - tigrisActiveBytes),
      classARequests: tigrisReq.class_a_requests || 0,
      classALimit,
      classBRequests: tigrisReq.class_b_requests || 0,
      classBLimit,
    },
    dbbyte: {
      configured: dbbyteConfigured,
      activeBytes: dbbyteActiveBytes,
      activeJobs: dbbyteActiveCount,
      budgetBytes: dbbyteBudget,
      remainingBytes: Math.max(0, dbbyteBudget - dbbyteActiveBytes),
      classARequests: dbbyteReq.class_a_requests || 0,
      classALimit: config.dbbyte.classAMonthlyLimit,
      classBRequests: dbbyteReq.class_b_requests || 0,
      classBLimit: config.dbbyte.classBMonthlyLimit,
    },
    filebase: {
      configured: filebaseConfigured,
      activeBytes: filebaseTotalBytes,
      lruBytes: filebaseLruBytes,
      stagingBytes: filebaseStagingBytes,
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
      enabled: config.staging.enableB2OfflineSharingFallback,
      configured: b2Configured,
      activeBytes: b2EmergencyActiveBytes,
      activeJobs: b2EmergencyActiveCount,
      dailyEgressBudgetBytes: config.staging.b2EmergencyDailyEgressBudgetBytes,
      classARequests: b2Req.class_a_requests || 0,
      classBRequests: b2Req.class_b_requests || 0,
    },
    routing: {
      primaryProvider,
      nextOfflineProvider,
      totalIndexedFiles,
      month: m,
    },
    warnings,
  };
}

/**
 * Selects the staging provider according to Cloudora V3 priority:
 *   1. Tigris primary temporary staging
 *   2. DBByte secondary temporary staging overflow
 *   3. Filebase tertiary staging overflow (long-term LRU pool)
 *   4. B2 emergency offline-sharing fallback ONLY when ENABLE_B2_OFFLINE_SHARING_FALLBACK=true
 */
export async function selectStagingProvider({
  encryptedSize,
  destOnline,
  allowEmergencyFallback = false,
}) {
  const size = Math.max(0, Number(encryptedSize) || 0);
  const tigris = new TigrisStorageProvider();
  const dbbyte = new DbbyteStorageProvider();
  const filebase = new FilebaseStorageProvider();
  const b2Emergency = new BackblazeB2EmergencyProvider();
  const summary = await getStagingUsageSummary();

  const rawPrimary = summary.routing?.primaryProvider || 'tigris';

  if (rawPrimary === 'filebase') {
    if (filebase.isConfigured() && size <= summary.filebase.budgetBytes && size <= summary.filebase.remainingBytes) {
      return {
        ok: true,
        providerName: 'filebase',
        provider: filebase,
        reason: 'Primary Filebase staging selected (saving Tigris/DBByte limits)',
      };
    }
  }

  const primary = rawPrimary === 'dbbyte' ? 'dbbyte' : 'tigris';
  const secondary = primary === 'tigris' ? 'dbbyte' : 'tigris';
  const providers = { tigris, dbbyte };
  const labels = { tigris: 'Tigris', dbbyte: 'DBByte' };

  const evalCandidate = (name) => {
    const inst = providers[name];
    const stats = summary[name];
    const exceedsBudget = size > stats.budgetBytes;
    const fitsRemaining = size <= stats.remainingBytes;
    const withinRequests = stats.classARequests < stats.classALimit && stats.classBRequests < stats.classBLimit;
    const ok = inst.isConfigured() && !exceedsBudget && fitsRemaining && withinRequests;
    const reason = !inst.isConfigured()
      ? `${labels[name]} is not configured`
      : exceedsBudget
      ? `File exceeds ${labels[name]} free storage allowance`
      : !fitsRemaining
      ? `${labels[name]} free staging pool is currently full; waiting for pending deliveries to complete`
      : `${labels[name]} monthly free request budget reached`;
    return { ok, inst, exceedsBudget, reason };
  };

  // 1. User-selected Primary staging provider (Tigris or DBByte)
  const first = evalCandidate(primary);
  if (first.ok) {
    return {
      ok: true,
      providerName: primary,
      provider: first.inst,
      reason: `Primary ${labels[primary]} temporary staging selected`,
    };
  }

  // 2. Secondary staging overflow (the other of Tigris / DBByte)
  const second = evalCandidate(secondary);
  if (second.ok) {
    return {
      ok: true,
      providerName: secondary,
      provider: second.inst,
      reason: `${labels[secondary]} overflow staging selected (${first.reason})`,
      fallbackReason: first.reason,
    };
  }

  const primaryReason = first.reason;
  const exceedsPrimaryBudget = first.exceedsBudget && second.exceedsBudget;

  // 3. Filebase tertiary staging overflow
  if (filebase.isConfigured() && size <= summary.filebase.budgetBytes && size <= summary.filebase.remainingBytes) {
    return {
      ok: true,
      providerName: 'filebase',
      provider: filebase,
      reason: `Filebase overflow staging selected (${primaryReason})`,
      fallbackReason: primaryReason,
    };
  }

  // 4. B2 emergency fallback (only when explicitly enabled)
  if (
    config.staging.enableB2OfflineSharingFallback &&
    allowEmergencyFallback &&
    !destOnline &&
    b2Emergency.isEnabled() &&
    size <= config.staging.b2EmergencyDailyEgressBudgetBytes
  ) {
    return {
      ok: true,
      providerName: 'b2_emergency',
      provider: b2Emergency,
      reason: `Emergency B2 offline-sharing fallback triggered (${primaryReason})`,
      fallbackReason: primaryReason,
    };
  }

  return {
    ok: false,
    providerName: null,
    provider: null,
    waitingStatus: 'WAITING_FOR_STORAGE',
    reason: primaryReason,
    exceedsFreeAllowance: exceedsPrimaryBudget,
  };
}
