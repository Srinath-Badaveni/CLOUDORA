import { col } from '../../db/mongo.js';
import { getStagingUsageSummary } from '../storage/StorageProviderRouter.js';
import { getIntelligencePrefs } from './prefsService.js';
import { isDeviceConnected } from '../../ws/agentHub.js';

/**
 * Storage Guardian reads real capacities, authentication states, pending delivery jobs,
 * recent failures, and device connectivity without altering storage routing or files.
 */
export async function evaluateStorageGuardian(userId) {
  const uid = String(userId);
  const [prefs, summary, devsCol, jobsCol, cacheCol, actCol] = await Promise.all([
    getIntelligencePrefs(uid),
    getStagingUsageSummary(uid),
    col('devices'),
    col('delivery_jobs'),
    col('file_metadata_cache'),
    col('activity_events'),
  ]);

  const warnPct = prefs.storageWarnPct;
  const criticalPct = prefs.storageCriticalPct;

  const [devices, pendingJobs, failedJobs, lastBackupDoc, recentFailEvents] = await Promise.all([
    devsCol.find({ user_id: uid }).toArray(),
    jobsCol
      .find({
        user_id: uid,
        status: { $in: ['STAGED', 'WAITING_FOR_AGENT', 'AGENT_CONNECTED', 'DELIVERING', 'FAILED_RETRYABLE'] },
      })
      .toArray(),
    jobsCol.find({ user_id: uid, status: { $in: ['FAILED_RETRYABLE', 'FAILED_PERMANENT'] } }).toArray(),
    cacheCol
      .find({
        user_id: uid,
        is_dir: false,
        is_thumb_pack: { $ne: true },
        is_deleted: { $ne: true },
      })
      .sort({ uploaded_at: -1, cached_at: -1 })
      .limit(1)
      .project({ uploaded_at: 1, cached_at: 1 })
      .toArray(),
    actCol
      .find({
        user_id: uid,
        status: 'failed',
        created_at: { $gte: new Date(Date.now() - 24 * 3600 * 1000) },
      })
      .sort({ created_at: -1 })
      .limit(20)
      .toArray(),
  ]);

  const providers = [];
  const findings = [];
  const recommendations = [];

  // 1. Google Drive accounts evaluation
  const gdAccounts = summary.gdrive?.accounts || [];
  let usableCloudCount = 0;

  for (const acc of gdAccounts) {
    const limit = Number(acc.limitBytes || 0);
    const used = Math.max(0, limit - Number(acc.freeUsableBytes || 0));
    const pct = limit > 0 ? Math.min(100, Math.round((used / limit) * 1000) / 10) : 0;
    const isReauth = acc.status === 'reauth_required';
    const isHealthy = Boolean(acc.enabled) && !isReauth && acc.mode !== 'disabled';
    if (isHealthy && pct < criticalPct) usableCloudCount++;

    let health = 'healthy';
    if (!acc.enabled || acc.mode === 'disabled') health = 'disabled';
    else if (isReauth) health = 'auth_expired';
    else if (pct >= criticalPct) health = 'critical';
    else if (pct >= warnPct) health = 'warning';

    providers.push({
      id: acc.id,
      provider: 'gdrive',
      label: acc.email || acc.label || acc.id,
      role: acc.mode || 'lru_cache',
      enabled: Boolean(acc.enabled),
      connected: !isReauth,
      authStatus: acc.status || 'connected',
      usedBytes: used,
      limitBytes: limit,
      availableBytes: Number(acc.freeUsableBytes || 0),
      utilizationPct: pct,
      health,
    });

    if (isReauth && acc.enabled) {
      findings.push({
        type: 'auth_expired',
        priority: 'CRITICAL',
        dedupKey: `auth_expired:gdrive:${acc.id}`,
        title: `Google Drive authorization expired`,
        message: `Reconnect ${acc.email || acc.id} in Cloud Services so backups and cache pulls can resume.`,
        actionRoute: 'cloud',
        provider: 'gdrive',
      });
    } else if (acc.enabled && limit > 0 && pct >= criticalPct) {
      findings.push({
        type: 'capacity_critical',
        priority: 'CRITICAL',
        dedupKey: `capacity_critical:gdrive:${acc.id}`,
        title: `Google Drive nearly full (${pct}%)`,
        message: `${acc.email || acc.id} is at ${pct}% utilization (above ${criticalPct}% threshold).`,
        actionRoute: 'cloud',
        provider: 'gdrive',
      });
      recommendations.push(`Link another Google Drive account or evict LRU cache on ${acc.email || acc.id}.`);
    } else if (acc.enabled && limit > 0 && pct >= warnPct) {
      findings.push({
        type: 'capacity_warning',
        priority: 'IMPORTANT',
        dedupKey: `capacity_warning:gdrive:${acc.id}`,
        title: `Google Drive storage warning (${pct}%)`,
        message: `${acc.email || acc.id} reached ${pct}% capacity (warning threshold: ${warnPct}%).`,
        actionRoute: 'cloud',
        provider: 'gdrive',
      });
    }
  }

  // 2. S3-compatible / B2 providers evaluation
  for (const key of ['tigris', 'dbbyte', 'filebase', 'b2']) {
    const raw = summary[key];
    const ctrlKey = key === 'b2' ? 'b2_emergency' : key;
    const ctrl = summary.providerControls?.[ctrlKey];
    if (!raw?.configured && !ctrl?.enabled) continue;

    const budget = Number(raw?.budgetBytes || 0);
    const used = Number(raw?.activeBytes || 0);
    const avail = Number(raw?.remainingBytes || Math.max(0, budget - used));
    const pct = budget > 0 ? Math.min(100, Math.round((used / budget) * 1000) / 10) : 0;
    const isDisconnected = Boolean(ctrl?.disconnected);
    const isEnabled = Boolean(ctrl?.enabled ?? raw?.configured);

    if (isEnabled && !isDisconnected && pct < criticalPct) usableCloudCount++;

    let health = 'healthy';
    if (!isEnabled) health = 'disabled';
    else if (isDisconnected) health = 'disconnected';
    else if (pct >= criticalPct) health = 'critical';
    else if (pct >= warnPct) health = 'warning';

    providers.push({
      id: ctrlKey,
      provider: ctrlKey,
      label: key.toUpperCase(),
      role: ctrl?.mode || 'staging',
      enabled: isEnabled,
      connected: !isDisconnected,
      authStatus: isDisconnected ? 'disconnected' : 'ok',
      usedBytes: used,
      limitBytes: budget,
      availableBytes: avail,
      utilizationPct: pct,
      health,
    });

    if (isEnabled && isDisconnected) {
      findings.push({
        type: 'provider_failure',
        priority: 'IMPORTANT',
        dedupKey: `provider_disconnected:${ctrlKey}`,
        title: `${key.toUpperCase()} storage disconnected`,
        message: `Test or reconnect ${key.toUpperCase()} credentials in Cloud Services.`,
        actionRoute: 'cloud',
        provider: ctrlKey,
      });
    } else if (isEnabled && budget > 0 && pct >= criticalPct) {
      findings.push({
        type: 'capacity_critical',
        priority: 'CRITICAL',
        dedupKey: `capacity_critical:${ctrlKey}`,
        title: `${key.toUpperCase()} budget critically full (${pct}%)`,
        message: `${key.toUpperCase()} staging/cache is at ${pct}% capacity.`,
        actionRoute: 'cloud',
        provider: ctrlKey,
      });
    } else if (isEnabled && budget > 0 && pct >= warnPct) {
      findings.push({
        type: 'capacity_warning',
        priority: 'IMPORTANT',
        dedupKey: `capacity_warning:${ctrlKey}`,
        title: `${key.toUpperCase()} capacity warning (${pct}%)`,
        message: `${key.toUpperCase()} reached ${pct}% capacity.`,
        actionRoute: 'cloud',
        provider: ctrlKey,
      });
    }
  }

  // 3. Devices & backup backlog evaluation
  const activeDevices = devices.filter((d) => d.status !== 'revoked');
  const onlineCount = activeDevices.filter((d) => isDeviceConnected(d.id) || d.status === 'online').length;
  const stalledThresholdMs = 30 * 60 * 1000;
  const stalledJobs = pendingJobs.filter(
    (j) => Date.now() - new Date(j.updated_at || j.created_at || 0).getTime() > stalledThresholdMs
  );

  if (activeDevices.length > 0 && onlineCount === 0 && pendingJobs.length > 0) {
    findings.push({
      type: 'agent_offline_backlog',
      priority: 'IMPORTANT',
      dedupKey: `agent_offline_backlog`,
      title: `Storage Agent offline with ${pendingJobs.length} pending upload(s)`,
      message: `Reconnect your Storage Agent phone so ${pendingJobs.length} queued backup item(s) can finish delivering.`,
      actionRoute: 'transfers',
    });
    recommendations.push(`Open Cloudora Agent on your phone to deliver ${pendingJobs.length} waiting file(s).`);
  }

  if (usableCloudCount === 0 && providers.length > 0) {
    findings.push({
      type: 'no_usable_cloud',
      priority: 'CRITICAL',
      dedupKey: `no_usable_cloud`,
      title: `No healthy cloud destination available`,
      message: `All configured cloud destinations are offline, full, or need re-authentication.`,
      actionRoute: 'cloud',
    });
  }

  const videoFailCount = recentFailEvents.filter((e) => e.media_kind === 'video').length;
  if (videoFailCount >= 3) {
    findings.push({
      type: 'repeated_video_failure',
      priority: 'IMPORTANT',
      dedupKey: `repeated_video_failure`,
      title: `Repeated video upload failures (${videoFailCount} in 24h)`,
      message: `Several video transfers failed recently. Check Agent connectivity and Video Cache quota.`,
      actionRoute: 'transfers',
    });
  } else if (recentFailEvents.length >= 3 || failedJobs.length >= 3) {
    findings.push({
      type: 'repeated_backup_failure',
      priority: 'IMPORTANT',
      dedupKey: `repeated_backup_failure`,
      title: `Backup transfers failing (${Math.max(recentFailEvents.length, failedJobs.length)} issue(s))`,
      message: `Inspect Upload Manager / Transfer Queue for stalled or failed uploads.`,
      actionRoute: 'transfers',
    });
  }

  if (stalledJobs.length > 0) {
    recommendations.push(`${stalledJobs.length} transfer(s) have been pending for over 30 minutes.`);
  }

  const lastDoc = lastBackupDoc[0];
  const lastBackupAt = lastDoc?.uploaded_at || lastDoc?.cached_at || null;

  const overallStatus = findings.some((f) => f.priority === 'CRITICAL')
    ? 'critical'
    : findings.some((f) => f.priority === 'IMPORTANT')
    ? 'warning'
    : 'healthy';

  return {
    overallStatus,
    thresholds: { warnPct, criticalPct },
    devices: {
      total: activeDevices.length,
      online: onlineCount,
      offline: Math.max(0, activeDevices.length - onlineCount),
    },
    backlog: {
      pendingJobs: pendingJobs.length,
      failedJobs: failedJobs.length,
      stalledJobs: stalledJobs.length,
      recentFailures24h: recentFailEvents.length,
    },
    lastBackupAt: lastBackupAt ? new Date(lastBackupAt).toISOString() : null,
    providers,
    findings,
    recommendations,
    evaluatedAt: new Date().toISOString(),
  };
}
