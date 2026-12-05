import { config } from '../../config.js';
import { col } from '../../db/mongo.js';
import { BackblazeB2EmergencyProvider } from './BackblazeB2EmergencyProvider.js';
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

export async function getStagingUsageSummary() {
  const jobsCol = await col('delivery_jobs');
  const usageCol = await col('storage_provider_usage');

  const activeJobs = await jobsCol
    .find({ status: { $in: ACTIVE_STAGING_STATUSES } })
    .toArray();

  let tigrisActiveBytes = 0;
  let b2EmergencyActiveBytes = 0;
  let tigrisActiveCount = 0;
  let b2EmergencyActiveCount = 0;

  for (const job of activeJobs) {
    const bytes = Number(job.encrypted_size || 0);
    if (job.provider === 'tigris') {
      tigrisActiveBytes += bytes;
      tigrisActiveCount += 1;
    } else if (job.provider === 'b2_emergency') {
      b2EmergencyActiveBytes += bytes;
      b2EmergencyActiveCount += 1;
    }
  }

  const m = currentMonth();
  const tigrisReq = (await usageCol.findOne({ id: `tigris:${m}` })) || { class_a_requests: 0, class_b_requests: 0 };
  const b2Req = (await usageCol.findOne({ id: `b2_emergency:${m}` })) || { class_a_requests: 0, class_b_requests: 0 };

  const tigrisBudget = config.tigris.freeStorageBudgetBytes;
  const classALimit = config.tigris.classAMonthlyLimit;
  const classBLimit = config.tigris.classBMonthlyLimit;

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

  return {
    tigris: {
      configured: new TigrisStorageProvider().isConfigured(),
      activeBytes: tigrisActiveBytes,
      activeJobs: tigrisActiveCount,
      budgetBytes: tigrisBudget,
      remainingBytes: Math.max(0, tigrisBudget - tigrisActiveBytes),
      classARequests: tigrisReq.class_a_requests || 0,
      classALimit,
      classBRequests: tigrisReq.class_b_requests || 0,
      classBLimit,
    },
    b2EmergencyFallback: {
      enabled: config.staging.enableB2OfflineSharingFallback,
      configured: new BackblazeB2EmergencyProvider().isConfigured(),
      activeBytes: b2EmergencyActiveBytes,
      activeJobs: b2EmergencyActiveCount,
      dailyEgressBudgetBytes: config.staging.b2EmergencyDailyEgressBudgetBytes,
      classARequests: b2Req.class_a_requests || 0,
      classBRequests: b2Req.class_b_requests || 0,
    },
    warnings,
  };
}

/**
 * Selects the staging provider according to strict Cloudora V3 priority:
 *   1. Direct device-to-device transfer (handled by caller when online & direct-capable)
 *   2. Tigris temporary staging (default for cloud-assisted sharing)
 *   3. Wait/Retry Tigris if capacity or request budget is exhausted
 *   4. B2 emergency offline-sharing fallback ONLY when ENABLE_B2_OFFLINE_SHARING_FALLBACK=true,
 *      destination is offline, and within B2's daily egress/cost budget.
 */
export async function selectStagingProvider({
  encryptedSize,
  destOnline,
  allowEmergencyFallback = false,
}) {
  const size = Math.max(0, Number(encryptedSize) || 0);
  const tigris = new TigrisStorageProvider();
  const b2Emergency = new BackblazeB2EmergencyProvider();
  const summary = await getStagingUsageSummary();

  // Check if a single file exceeds Tigris's entire 5 GB free budget
  const exceedsTotalTigrisBudget = size > summary.tigris.budgetBytes;
  const fitsRemainingTigris = size <= summary.tigris.remainingBytes;
  const withinTigrisRequests =
    summary.tigris.classARequests < summary.tigris.classALimit &&
    summary.tigris.classBRequests < summary.tigris.classBLimit;

  if (tigris.isConfigured() && !exceedsTotalTigrisBudget && fitsRemainingTigris && withinTigrisRequests) {
    return {
      ok: true,
      providerName: 'tigris',
      provider: tigris,
      reason: 'Primary Tigris temporary staging selected',
    };
  }

  const tigrisReason = !tigris.isConfigured()
    ? 'Tigris is not configured'
    : exceedsTotalTigrisBudget
    ? 'File exceeds Tigris 5 GB free storage allowance'
    : !fitsRemainingTigris
    ? 'Tigris free staging pool is currently full; waiting for pending deliveries to complete'
    : 'Tigris monthly free request budget reached';

  // B2 emergency fallback is ONLY permitted when explicitly enabled, destination is offline, and within budget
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
      reason: `Emergency B2 offline-sharing fallback triggered (${tigrisReason})`,
      fallbackReason: tigrisReason,
    };
  }

  return {
    ok: false,
    providerName: null,
    provider: null,
    waitingStatus: 'WAITING_FOR_STORAGE',
    reason: tigrisReason,
    exceedsFreeAllowance: exceedsTotalTigrisBudget,
  };
}
