import React, { useCallback, useEffect, useState } from 'react';
import {
  Activity, AlertTriangle, ArrowRight, CheckCircle2, Cloud, Database, Download,
  HardDrive, Layers, Pause, Play, RefreshCw, Server, Trash2, Wifi, WifiOff,
} from 'lucide-react';
import { apiFetch, formatBytes, formatTime } from '../api/client';
import { Button } from '../components/Button';
import { Card, StatusPill } from '../components/Card';
import { ProgressBar } from '../components/StorageRing';
import { useToast } from '../components/Toast';
import { Device } from '../types';

interface Props {
  devices: Device[];
  onReload?: () => void;
}

interface DeliveryJob {
  id: string;
  dest_device_id: string;
  provider: string | null;
  encrypted_size: number;
  status: string;
  created_at?: string;
  updated_at?: string;
  expires_at?: string;
  last_error?: string | null;
  exceeds_free_allowance?: boolean;
}

interface UsageSummary {
  tigris: {
    configured: boolean;
    activeBytes: number;
    activeJobs: number;
    budgetBytes: number;
    remainingBytes: number;
    classARequests: number;
    classALimit: number;
    classBRequests: number;
    classBLimit: number;
  };
  dbbyte: {
    configured: boolean;
    activeBytes: number;
    activeJobs: number;
    budgetBytes: number;
    remainingBytes: number;
    classARequests: number;
    classALimit: number;
    classBRequests: number;
    classBLimit: number;
  };
  filebase: {
    configured: boolean;
    activeBytes: number;
    lruBytes?: number;
    stagingBytes?: number;
    cachedObjects: number;
    activeJobs: number;
    budgetBytes: number;
    remainingBytes: number;
    classARequests: number;
    classBRequests: number;
  };
  b2?: {
    configured: boolean;
    activeBytes: number;
    headTailCount: number;
    fullObjectCount: number;
    budgetBytes: number;
    remainingBytes: number;
  };
  b2EmergencyFallback: {
    enabled: boolean;
    configured: boolean;
    activeBytes: number;
    activeJobs: number;
    dailyEgressBudgetBytes: number;
    classARequests: number;
    classBRequests: number;
  };
  routing?: {
    primaryProvider?: 'tigris' | 'dbbyte' | 'filebase';
    nextOfflineProvider: string | null;
    totalIndexedFiles: number;
    month: string;
  };
  retentionDays?: number;
  warnings: string[];
}

const PROVIDER_LABELS: Record<string, string> = {
  tigris: 'Tigris (Tier 1 Staging)',
  dbbyte: 'DBByte (Tier 2 Overflow)',
  filebase: 'Filebase (Tier 3 LRU)',
  b2_emergency: 'Backblaze B2 (Emergency)',
  b2: 'Backblaze B2 (Video Cache)',
};

function pct(used: number, budget: number): number {
  if (!budget || budget <= 0) return 0;
  return Math.min(100, Math.round((used / budget) * 1000) / 10);
}

function usageTone(percent: number): 'ok' | 'warn' | 'danger' {
  if (percent >= 90) return 'danger';
  if (percent >= 70) return 'warn';
  return 'ok';
}

function jobTone(status: string): 'ok' | 'warn' | 'danger' | 'accent' {
  if (status === 'COMPLETED' || status === 'CLEANED_UP') return 'ok';
  if (status === 'FAILED_PERMANENT') return 'danger';
  if (status === 'FAILED_RETRYABLE' || status === 'EXPIRED') return 'warn';
  return 'accent';
}

interface FilebaseCachedItem {
  id: string;
  deviceId: string;
  volumeKey: string;
  fileId: string;
  name: string;
  size: number;
  objectKey: string | null;
  lastAccessedAt: string | null;
  pinRequested: boolean;
  pinRequestedAt: string | null;
}

export const CloudServicesPage: React.FC<Props> = ({ devices, onReload }) => {
  const { showToast } = useToast();
  const [usage, setUsage] = useState<UsageSummary | null>(null);
  const [jobs, setJobs] = useState<DeliveryJob[]>([]);
  const [fbItems, setFbItems] = useState<FilebaseCachedItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [cleaning, setCleaning] = useState(false);
  const [syncingPinId, setSyncingPinId] = useState<string | null>(null);
  const [switchingPrimary, setSwitchingPrimary] = useState(false);
  const [livePolling, setLivePolling] = useState(true);
  const [lastUpdated, setLastUpdated] = useState<Date | null>(null);

  const loadCloudState = useCallback(async (silent = false) => {
    if (!silent) setLoading(true);
    try {
      const [uRes, jRes, fbRes] = await Promise.all([
        apiFetch<UsageSummary>('/api/delivery/usage'),
        apiFetch<{ jobs: DeliveryJob[] }>('/api/delivery/jobs'),
        apiFetch<{ items: FilebaseCachedItem[] }>('/api/delivery/filebase/cached'),
      ]);
      setUsage(uRes);
      setJobs(jRes.jobs || []);
      setFbItems(fbRes.items || []);
      setLastUpdated(new Date());
    } catch (err: any) {
      if (!silent) showToast(err?.message || 'Failed to load cloud service telemetry', 'danger');
    } finally {
      if (!silent) setLoading(false);
    }
  }, [showToast]);

  useEffect(() => {
    loadCloudState(false);
  }, [loadCloudState]);

  useEffect(() => {
    if (!livePolling) return;
    const timer = window.setInterval(() => {
      loadCloudState(true);
    }, 5000);
    return () => window.clearInterval(timer);
  }, [livePolling, loadCloudState]);

  const handleCleanup = async (purgeFailed = false) => {
    setCleaning(true);
    try {
      const res = await apiFetch<{ cleanedDelivered?: number; cleanedExpired?: number; purgedFailed?: number }>(
        '/api/delivery/cleanup',
        {
          method: 'POST',
          body: JSON.stringify({ purgeFailed }),
        }
      );
      if (purgeFailed) {
        showToast(`Cleared ${res.purgedFailed || 0} failed/stuck job(s)`, 'ok');
      } else {
        const total = (res.cleanedDelivered || 0) + (res.cleanedExpired || 0);
        showToast(`Cleaned ${total} expired/delivered staging object(s)`, 'ok');
      }
      await loadCloudState(true);
      onReload?.();
    } catch (err: any) {
      showToast(err?.message || 'Staging cleanup failed', 'danger');
    } finally {
      setCleaning(false);
    }
  };

  const handleFilebaseDownload = async (item: FilebaseCachedItem) => {
    try {
      const res = await apiFetch<{ downloadUrl: string }>('/api/delivery/filebase/download-url', {
        method: 'POST',
        body: JSON.stringify({
          deviceId: item.deviceId,
          volumeKey: item.volumeKey,
          fileId: item.fileId,
        }),
      });
      window.open(res.downloadUrl, '_blank', 'noopener,noreferrer');
      showToast(`Opened "${item.name}" from Filebase (LRU timestamp refreshed)`, 'ok');
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to download from Filebase', 'danger');
    }
  };

  const handleFilebaseEvict = async (item: FilebaseCachedItem) => {
    try {
      await apiFetch(
        `/api/delivery/filebase/cached/${encodeURIComponent(item.deviceId)}/${encodeURIComponent(item.volumeKey)}/${encodeURIComponent(item.fileId)}`,
        { method: 'DELETE' }
      );
      showToast(`Removed "${item.name}" from Filebase cache`, 'ok');
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to remove from Filebase', 'danger');
    }
  };

  const syncSingleToFilebase = async (item: FilebaseCachedItem): Promise<boolean> => {
    const dlResp = await fetch(
      `/api/transfers/download?deviceId=${encodeURIComponent(item.deviceId)}&volumeKey=${encodeURIComponent(item.volumeKey)}&fileId=${encodeURIComponent(item.fileId)}`,
      { credentials: 'include' }
    );
    if (!dlResp.ok) {
      return false;
    }
    const cipherBuf = await dlResp.arrayBuffer();
    const cipherBlob = new Blob([cipherBuf], { type: 'text/plain' });
    const initRes = await apiFetch<{ objectKey: string; uploadUrl: string }>('/api/delivery/filebase/cache-init', {
      method: 'POST',
      body: JSON.stringify({
        deviceId: item.deviceId,
        volumeKey: item.volumeKey,
        fileId: item.fileId,
        encryptedSize: cipherBlob.size,
      }),
    });
    let putOk = false;
    try {
      const up = await fetch(initRes.uploadUrl, {
        method: 'PUT',
        headers: { 'Content-Type': 'text/plain' },
        body: cipherBlob,
      });
      putOk = up.ok;
    } catch {
      putOk = false;
    }
    if (!putOk) {
      const proxyUp = await fetch(
        `/api/delivery/filebase/proxy-upload?objectKey=${encodeURIComponent(initRes.objectKey)}`,
        {
          method: 'PUT',
          credentials: 'include',
          headers: { 'Content-Type': 'text/plain' },
          body: cipherBlob,
        }
      );
      putOk = proxyUp.ok;
    }
    if (!putOk) return false;
    await apiFetch('/api/delivery/filebase/cache-complete', {
      method: 'POST',
      body: JSON.stringify({
        deviceId: item.deviceId,
        volumeKey: item.volumeKey,
        fileId: item.fileId,
        objectKey: initRes.objectKey,
        encryptedSize: cipherBlob.size,
      }),
    });
    return true;
  };

  const handleSyncPendingItem = async (item: FilebaseCachedItem) => {
    setSyncingPinId(item.id);
    try {
      const ok = await syncSingleToFilebase(item);
      if (ok) {
        showToast(`Synced "${item.name}" to Filebase LRU cache`, 'ok');
      } else {
        showToast(`"${item.name}" cannot be fetched yet (Agent offline and not staged)`, 'danger');
      }
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Filebase sync failed', 'danger');
    } finally {
      setSyncingPinId(null);
    }
  };

  const handleSyncAllPending = async () => {
    const pending = fbItems.filter((i) => !i.objectKey);
    if (!pending.length) return;
    setSyncingPinId('ALL');
    let synced = 0;
    try {
      for (const item of pending) {
        const ok = await syncSingleToFilebase(item).catch(() => false);
        if (ok) synced += 1;
      }
      showToast(
        synced > 0
          ? `Synced ${synced} of ${pending.length} pending file(s) to Filebase`
          : 'No pending files available to sync right now (Agent offline)',
        synced > 0 ? 'ok' : 'danger'
      );
      await loadCloudState(true);
    } finally {
      setSyncingPinId(null);
    }
  };

  const handleSwitchPrimary = async (primaryProvider: 'tigris' | 'dbbyte' | 'filebase') => {
    setSwitchingPrimary(true);
    try {
      await apiFetch('/api/delivery/routing/primary', {
        method: 'POST',
        body: JSON.stringify({ primaryProvider }),
      });
      const label =
        primaryProvider === 'dbbyte'
          ? 'DBByte'
          : primaryProvider === 'filebase'
            ? 'Filebase'
            : 'Tigris';
      showToast(`Switched Primary (Tier 1) staging to ${label}`, 'ok');
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to switch primary provider', 'danger');
    } finally {
      setSwitchingPrimary(false);
    }
  };

  const onlineDevices = devices.filter((d) => d.status === 'online');
  const activeJobs = jobs.filter(
    (j) => !['COMPLETED', 'CLEANED_UP', 'FAILED_PERMANENT', 'EXPIRED'].includes(j.status)
  );
  const primaryProvider: 'tigris' | 'dbbyte' | 'filebase' =
    usage?.routing?.primaryProvider === 'dbbyte'
      ? 'dbbyte'
      : usage?.routing?.primaryProvider === 'filebase'
        ? 'filebase'
        : 'tigris';
  const tierOrder: ('tigris' | 'dbbyte' | 'filebase')[] =
    primaryProvider === 'dbbyte'
      ? ['dbbyte', 'tigris', 'filebase']
      : primaryProvider === 'filebase'
        ? ['filebase', 'tigris', 'dbbyte']
        : ['tigris', 'dbbyte', 'filebase'];
  const nextProviderKey = usage?.routing?.nextOfflineProvider || null;
  const nextProviderLabel = nextProviderKey ? PROVIDER_LABELS[nextProviderKey] || nextProviderKey : 'None available';

  const totalCloudBudget =
    (usage?.tigris.configured ? usage.tigris.budgetBytes : 0) +
    (usage?.dbbyte.configured ? usage.dbbyte.budgetBytes : 0) +
    (usage?.filebase.configured ? usage.filebase.budgetBytes : 0) +
    (usage?.b2?.configured ? usage.b2.budgetBytes : 0);

  const totalCloudUsed =
    (usage?.tigris.activeBytes || 0) +
    (usage?.dbbyte.activeBytes || 0) +
    (usage?.filebase.activeBytes || 0) +
    (usage?.b2?.activeBytes || 0);

  const totalCloudRemaining = Math.max(0, totalCloudBudget - totalCloudUsed);

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      {/* Header / Controls */}
      <Card>
        <div
          style={{
            display: 'flex',
            flexWrap: 'wrap',
            alignItems: 'center',
            justifyContent: 'space-between',
            gap: 12,
          }}
        >
          <div>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              <Cloud size={20} />
              <span style={{ fontWeight: 700, fontSize: 'var(--text-lg)' }}>
                Cloud Services &amp; Live Routing
              </span>
              <StatusPill tone={livePolling ? 'ok' : 'warn'}>
                {livePolling ? 'Live 5s' : 'Paused'}
              </StatusPill>
            </div>
            <div style={{ color: 'var(--muted)', fontSize: 'var(--text-sm)', marginTop: 4 }}>
              Real-time storage capacity, Class A/B request budgets, and automatic multi-cloud routing telemetry.
              {lastUpdated ? ` Updated ${lastUpdated.toLocaleTimeString()}.` : ''}
            </div>
          </div>

          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
            <Button
              variant="secondary"
              size="sm"
              onClick={() => setLivePolling((p) => !p)}
            >
              {livePolling ? <Pause size={14} /> : <Play size={14} />}
              <span>{livePolling ? 'Pause Live' : 'Resume Live'}</span>
            </Button>
            <Button
              variant="secondary"
              size="sm"
              onClick={() => loadCloudState(false)}
              disabled={loading}
            >
              <RefreshCw size={14} />
              <span>Refresh</span>
            </Button>
            <Button
              variant="secondary"
              size="sm"
              onClick={() => handleCleanup(false)}
              disabled={cleaning}
            >
              <Trash2 size={14} />
              <span>{cleaning ? 'Cleaning...' : 'Run Staging Cleanup'}</span>
            </Button>
            <Button
              variant="secondary"
              size="sm"
              onClick={() => handleCleanup(true)}
              disabled={cleaning}
            >
              <Trash2 size={14} />
              <span>Clear Failed Jobs</span>
            </Button>
          </div>
        </div>
      </Card>

      {/* Warnings */}
      {usage?.warnings && usage.warnings.length > 0 && (
        <Card>
          <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
            {usage.warnings.map((w, idx) => (
              <div
                key={idx}
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  gap: 8,
                  color: 'var(--warn)',
                  fontSize: 'var(--text-sm)',
                  fontWeight: 500,
                }}
              >
                <AlertTriangle size={16} />
                <span>{w}</span>
              </div>
            ))}
          </div>
        </Card>
      )}

      {/* Live Data Routing Pipeline Banner */}
      <Card title="Live Data Flow &amp; Routing Target">
        <div
          style={{
            display: 'grid',
            gridTemplateColumns: 'repeat(auto-fit, minmax(220px, 1fr))',
            gap: 12,
            marginBottom: 14,
          }}
        >
          <div
            style={{
              padding: 12,
              borderRadius: 10,
              border: '1px solid var(--border)',
              background: 'var(--bg-subtle, rgba(128,128,128,0.06))',
            }}
          >
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginBottom: 4 }}>
              Agent Direct Path
            </div>
            <div style={{ display: 'flex', alignItems: 'center', gap: 6, fontWeight: 600 }}>
              {onlineDevices.length > 0 ? <Wifi size={16} /> : <WifiOff size={16} />}
              <span>
                {onlineDevices.length > 0
                  ? `${onlineDevices.length} Agent(s) Online (Zero Cloud Staging)`
                  : 'Destination Offline -> Cloud Staging Active'}
              </span>
            </div>
          </div>

          <div
            style={{
              padding: 12,
              borderRadius: 10,
              border: '1px solid var(--border)',
              background: 'var(--bg-subtle, rgba(128,128,128,0.06))',
            }}
          >
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginBottom: 4 }}>
              Next Offline Staging Target
            </div>
            <div style={{ display: 'flex', alignItems: 'center', gap: 6, fontWeight: 600 }}>
              <Activity size={16} />
              <span>{nextProviderLabel}</span>
            </div>
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, marginTop: 8 }}>
              <Button
                variant={primaryProvider === 'tigris' ? 'primary' : 'secondary'}
                size="sm"
                disabled={switchingPrimary || !usage?.tigris.configured}
                onClick={() => handleSwitchPrimary('tigris')}
              >
                Tigris Primary
              </Button>
              <Button
                variant={primaryProvider === 'dbbyte' ? 'primary' : 'secondary'}
                size="sm"
                disabled={switchingPrimary || !usage?.dbbyte.configured}
                onClick={() => handleSwitchPrimary('dbbyte')}
              >
                DBByte Primary
              </Button>
              <Button
                variant={primaryProvider === 'filebase' ? 'primary' : 'secondary'}
                size="sm"
                disabled={switchingPrimary || !usage?.filebase.configured}
                onClick={() => handleSwitchPrimary('filebase')}
              >
                Filebase Primary
              </Button>
            </div>
          </div>

          <div
            style={{
              padding: 12,
              borderRadius: 10,
              border: '1px solid var(--border)',
              background: 'var(--bg-subtle, rgba(128,128,128,0.06))',
            }}
          >
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginBottom: 4 }}>
              Combined Cloud Headroom
            </div>
            <div style={{ fontWeight: 600 }}>
              {formatBytes(totalCloudRemaining)} left of {formatBytes(totalCloudBudget)}
            </div>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginTop: 2 }}>
              {formatBytes(totalCloudUsed)} used · {activeJobs.length} active transfer(s) ·{' '}
              {usage?.routing?.totalIndexedFiles ?? 0} indexed files
            </div>
          </div>
        </div>

        {/* Tier Waterfall Visual */}
        <div
          style={{
            display: 'flex',
            flexWrap: 'wrap',
            alignItems: 'center',
            gap: 8,
            fontSize: 'var(--text-xs)',
          }}
        >
          <StatusPill tone={onlineDevices.length > 0 ? 'ok' : 'accent'}>
            1. Online Agent Direct
          </StatusPill>
          {tierOrder.map((tier, idx) => {
            const label = tier === 'tigris' ? 'Tigris' : tier === 'dbbyte' ? 'DBByte' : 'Filebase LRU';
            const role = idx === 0 ? 'Primary' : idx === 1 ? 'Overflow' : 'Tier 3';
            const tierCfg = usage?.[tier];
            return (
              <React.Fragment key={tier}>
                <ArrowRight size={14} style={{ color: 'var(--muted)' }} />
                <StatusPill
                  tone={
                    nextProviderKey === tier
                      ? 'accent'
                      : tierCfg?.configured
                        ? 'ok'
                        : 'warn'
                  }
                >
                  {idx + 2}. {label} ({role}: {formatBytes(tierCfg?.remainingBytes || 0)} left)
                </StatusPill>
              </React.Fragment>
            );
          })}
          <ArrowRight size={14} style={{ color: 'var(--muted)' }} />
          <StatusPill
            tone={usage?.b2EmergencyFallback.enabled ? 'warn' : 'ok'}
          >
            5. B2 Emergency ({usage?.b2EmergencyFallback.enabled ? 'Enabled' : 'Standby'})
          </StatusPill>
        </div>
      </Card>

      {/* 4 Provider Cards */}
      <div
        style={{
          display: 'grid',
          gridTemplateColumns: 'repeat(auto-fit, minmax(280px, 1fr))',
          gap: 16,
        }}
      >
        {/* Tigris */}
        <Card>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 10 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontWeight: 700 }}>
              <Database size={18} />
              <span>Tigris ({primaryProvider === 'tigris' ? 'Tier 1 Primary' : 'Tier 2 Overflow'})</span>
            </div>
            <StatusPill
              tone={
                !usage?.tigris.configured
                  ? 'danger'
                  : nextProviderKey === 'tigris'
                    ? 'accent'
                    : usageTone(pct(usage?.tigris.activeBytes || 0, usage?.tigris.budgetBytes || 1))
              }
            >
              {!usage?.tigris.configured
                ? 'Not Configured'
                : nextProviderKey === 'tigris'
                  ? 'Active Target'
                  : primaryProvider === 'tigris'
                    ? 'Overflowed'
                    : 'Standby'}
            </StatusPill>
          </div>

          <div style={{ fontSize: 'var(--text-sm)', marginBottom: 6 }}>
            <strong>{formatBytes(usage?.tigris.remainingBytes || 0)}</strong> left of{' '}
            {formatBytes(usage?.tigris.budgetBytes || 0)}
          </div>
          <ProgressBar
            percent={pct(usage?.tigris.activeBytes || 0, usage?.tigris.budgetBytes || 1)}
          />
          <div
            style={{
              display: 'flex',
              justifyContent: 'space-between',
              fontSize: 'var(--text-xs)',
              color: 'var(--muted)',
              marginTop: 6,
            }}
          >
            <span>Used: {formatBytes(usage?.tigris.activeBytes || 0)}</span>
            <span>Active jobs: {usage?.tigris.activeJobs || 0}</span>
          </div>

          <div
            style={{
              marginTop: 12,
              paddingTop: 10,
              borderTop: '1px solid var(--border)',
              display: 'flex',
              flexDirection: 'column',
              gap: 4,
              fontSize: 'var(--text-xs)',
            }}
          >
            <div style={{ display: 'flex', justifyContent: 'space-between' }}>
              <span style={{ color: 'var(--muted)' }}>Class A (Writes/Lists)</span>
              <span>
                {(usage?.tigris.classARequests || 0).toLocaleString()} /{' '}
                {(usage?.tigris.classALimit || 0).toLocaleString()}
              </span>
            </div>
            <div style={{ display: 'flex', justifyContent: 'space-between' }}>
              <span style={{ color: 'var(--muted)' }}>Class B (Reads)</span>
              <span>
                {(usage?.tigris.classBRequests || 0).toLocaleString()} /{' '}
                {(usage?.tigris.classBLimit || 0).toLocaleString()}
              </span>
            </div>
          </div>
        </Card>

        {/* DBByte */}
        <Card>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 10 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontWeight: 700 }}>
              <Server size={18} />
              <span>DBByte ({primaryProvider === 'dbbyte' ? 'Tier 1 Primary' : 'Tier 2 Overflow'})</span>
            </div>
            <StatusPill
              tone={
                !usage?.dbbyte.configured
                  ? 'danger'
                  : nextProviderKey === 'dbbyte'
                    ? 'accent'
                    : usageTone(pct(usage?.dbbyte.activeBytes || 0, usage?.dbbyte.budgetBytes || 1))
              }
            >
              {!usage?.dbbyte.configured
                ? 'Not Configured'
                : nextProviderKey === 'dbbyte'
                  ? 'Active Target'
                  : primaryProvider === 'dbbyte'
                    ? 'Overflowed'
                    : 'Standby'}
            </StatusPill>
          </div>

          <div style={{ fontSize: 'var(--text-sm)', marginBottom: 6 }}>
            <strong>{formatBytes(usage?.dbbyte.remainingBytes || 0)}</strong> left of{' '}
            {formatBytes(usage?.dbbyte.budgetBytes || 0)}
          </div>
          <ProgressBar
            percent={pct(usage?.dbbyte.activeBytes || 0, usage?.dbbyte.budgetBytes || 1)}
          />
          <div
            style={{
              display: 'flex',
              justifyContent: 'space-between',
              fontSize: 'var(--text-xs)',
              color: 'var(--muted)',
              marginTop: 6,
            }}
          >
            <span>Used: {formatBytes(usage?.dbbyte.activeBytes || 0)}</span>
            <span>Active jobs: {usage?.dbbyte.activeJobs || 0}</span>
          </div>

          <div
            style={{
              marginTop: 12,
              paddingTop: 10,
              borderTop: '1px solid var(--border)',
              display: 'flex',
              flexDirection: 'column',
              gap: 4,
              fontSize: 'var(--text-xs)',
            }}
          >
            <div style={{ display: 'flex', justifyContent: 'space-between' }}>
              <span style={{ color: 'var(--muted)' }}>Class A (Writes/Lists)</span>
              <span>
                {(usage?.dbbyte.classARequests || 0).toLocaleString()} /{' '}
                {(usage?.dbbyte.classALimit || 0).toLocaleString()}
              </span>
            </div>
            <div style={{ display: 'flex', justifyContent: 'space-between' }}>
              <span style={{ color: 'var(--muted)' }}>Class B (Reads)</span>
              <span>
                {(usage?.dbbyte.classBRequests || 0).toLocaleString()} /{' '}
                {(usage?.dbbyte.classBLimit || 0).toLocaleString()}
              </span>
            </div>
          </div>
        </Card>

        {/* Filebase */}
        <Card>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 10 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontWeight: 700 }}>
              <Layers size={18} />
              <span>Filebase ({primaryProvider === 'filebase' ? 'Tier 1 Primary' : 'Tier 3 LRU'})</span>
            </div>
            <StatusPill
              tone={
                !usage?.filebase.configured
                  ? 'danger'
                  : nextProviderKey === 'filebase'
                    ? 'accent'
                    : 'ok'
              }
            >
              {!usage?.filebase.configured
                ? 'Not Configured'
                : nextProviderKey === 'filebase'
                  ? 'Active Target'
                  : 'LRU Cache'}
            </StatusPill>
          </div>

          <div style={{ fontSize: 'var(--text-sm)', marginBottom: 6 }}>
            <strong>{formatBytes(usage?.filebase.remainingBytes || 0)}</strong> left of{' '}
            {formatBytes(usage?.filebase.budgetBytes || 0)}
          </div>
          <ProgressBar
            percent={pct(usage?.filebase.activeBytes || 0, usage?.filebase.budgetBytes || 1)}
          />
          <div
            style={{
              display: 'flex',
              justifyContent: 'space-between',
              fontSize: 'var(--text-xs)',
              color: 'var(--muted)',
              marginTop: 6,
            }}
          >
            <span>Used: {formatBytes(usage?.filebase.activeBytes || 0)}</span>
            <span>
              {usage?.filebase.cachedObjects || 0} LRU obj · {usage?.filebase.activeJobs || 0} job(s)
            </span>
          </div>

          <div
            style={{
              marginTop: 12,
              paddingTop: 10,
              borderTop: '1px solid var(--border)',
              display: 'flex',
              flexDirection: 'column',
              gap: 4,
              fontSize: 'var(--text-xs)',
            }}
          >
            <div style={{ display: 'flex', justifyContent: 'space-between' }}>
              <span style={{ color: 'var(--muted)' }}>LRU Cache / Staging</span>
              <span>
                {formatBytes(usage?.filebase.lruBytes || 0)} / {formatBytes(usage?.filebase.stagingBytes || 0)}
              </span>
            </div>
            <div style={{ display: 'flex', justifyContent: 'space-between' }}>
              <span style={{ color: 'var(--muted)' }}>Class A Requests</span>
              <span>{(usage?.filebase.classARequests || 0).toLocaleString()}</span>
            </div>
            <div style={{ display: 'flex', justifyContent: 'space-between' }}>
              <span style={{ color: 'var(--muted)' }}>Class B Requests</span>
              <span>{(usage?.filebase.classBRequests || 0).toLocaleString()}</span>
            </div>
          </div>
        </Card>

        {/* Backblaze B2 */}
        <Card>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 10 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontWeight: 700 }}>
              <HardDrive size={18} />
              <span>Backblaze B2 (Video + Fallback)</span>
            </div>
            <StatusPill
              tone={
                !usage?.b2?.configured
                  ? 'danger'
                  : usageTone(pct(usage?.b2?.activeBytes || 0, usage?.b2?.budgetBytes || 1))
              }
            >
              {!usage?.b2?.configured ? 'Not Configured' : 'Video Cache'}
            </StatusPill>
          </div>

          <div style={{ fontSize: 'var(--text-sm)', marginBottom: 6 }}>
            <strong>{formatBytes(usage?.b2?.remainingBytes || 0)}</strong> left of{' '}
            {formatBytes(usage?.b2?.budgetBytes || 0)}
          </div>
          <ProgressBar
            percent={pct(usage?.b2?.activeBytes || 0, usage?.b2?.budgetBytes || 1)}
          />
          <div
            style={{
              display: 'flex',
              justifyContent: 'space-between',
              fontSize: 'var(--text-xs)',
              color: 'var(--muted)',
              marginTop: 6,
            }}
          >
            <span>Used: {formatBytes(usage?.b2?.activeBytes || 0)}</span>
            <span>
              {usage?.b2?.headTailCount || 0} Head+Tail · {usage?.b2?.fullObjectCount || 0} Full
            </span>
          </div>

          <div
            style={{
              marginTop: 12,
              paddingTop: 10,
              borderTop: '1px solid var(--border)',
              display: 'flex',
              flexDirection: 'column',
              gap: 4,
              fontSize: 'var(--text-xs)',
            }}
          >
            <div style={{ display: 'flex', justifyContent: 'space-between' }}>
              <span style={{ color: 'var(--muted)' }}>Emergency Fallback</span>
              <span>
                {usage?.b2EmergencyFallback.enabled ? 'Enabled' : 'Disabled'} (
                {usage?.b2EmergencyFallback.activeJobs || 0} job(s))
              </span>
            </div>
            <div style={{ display: 'flex', justifyContent: 'space-between' }}>
              <span style={{ color: 'var(--muted)' }}>Emergency Daily Egress Cap</span>
              <span>{formatBytes(usage?.b2EmergencyFallback.dailyEgressBudgetBytes || 0)}</span>
            </div>
          </div>
        </Card>
      </div>

      {/* Live Staging & Routing Feed */}
      <Card title={`Recent Cloud Routing & Staging Jobs (${jobs.length})`}>
        {jobs.length === 0 ? (
          <div
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: 8,
              color: 'var(--muted)',
              fontSize: 'var(--text-sm)',
              padding: '8px 0',
            }}
          >
            <CheckCircle2 size={16} />
            <span>No staging jobs recorded yet. Direct Agent transfers bypass cloud staging completely.</span>
          </div>
        ) : (
          <div style={{ overflowX: 'auto' }}>
            <table style={{ width: '100%', borderCollapse: 'collapse', fontSize: 'var(--text-sm)' }}>
              <thead>
                <tr style={{ textAlign: 'left', color: 'var(--muted)', borderBottom: '1px solid var(--border)' }}>
                  <th style={{ padding: '8px 10px' }}>Target Cloud</th>
                  <th style={{ padding: '8px 10px' }}>Status</th>
                  <th style={{ padding: '8px 10px' }}>Encrypted Size</th>
                  <th style={{ padding: '8px 10px' }}>Destination Device</th>
                  <th style={{ padding: '8px 10px' }}>Updated / Expires</th>
                </tr>
              </thead>
              <tbody>
                {jobs.slice(0, 25).map((job) => (
                  <tr key={job.id} style={{ borderBottom: '1px solid var(--border)' }}>
                    <td style={{ padding: '8px 10px', fontWeight: 600 }}>
                      {job.provider ? PROVIDER_LABELS[job.provider] || job.provider : 'Direct / Unassigned'}
                    </td>
                    <td style={{ padding: '8px 10px' }}>
                      <StatusPill tone={jobTone(job.status)}>{job.status}</StatusPill>
                      {job.last_error && (
                        <div style={{ color: 'var(--danger)', fontSize: 'var(--text-xs)', marginTop: 2 }}>
                          {job.last_error}
                        </div>
                      )}
                    </td>
                    <td style={{ padding: '8px 10px' }}>{formatBytes(job.encrypted_size || 0)}</td>
                    <td style={{ padding: '8px 10px', fontFamily: 'monospace', fontSize: 'var(--text-xs)' }}>
                      {job.dest_device_id}
                    </td>
                    <td style={{ padding: '8px 10px', color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>
                      {job.updated_at ? formatTime(job.updated_at) : job.created_at ? formatTime(job.created_at) : '—'}
                      {job.expires_at ? ` · exp ${formatTime(job.expires_at)}` : ''}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Card>

      {/* Filebase LRU Cache & Pinned Files */}
      <Card title={`Filebase LRU Cache & Pinned Files (${fbItems.length})`}>
        {fbItems.some((i) => !i.objectKey) && (
          <div style={{ display: 'flex', justifyContent: 'flex-end', marginBottom: 10 }}>
            <Button
              variant="secondary"
              size="sm"
              disabled={syncingPinId !== null}
              onClick={handleSyncAllPending}
            >
              <RefreshCw size={13} />
              <span>{syncingPinId === 'ALL' ? 'Syncing...' : 'Sync All Pending to Filebase'}</span>
            </Button>
          </div>
        )}
        {fbItems.length === 0 ? (
          <div style={{ color: 'var(--muted)', fontSize: 'var(--text-sm)', padding: '6px 0' }}>
            No files pinned to Filebase yet. Select files in <strong>My Files</strong> and click{' '}
            <strong>Store in Filebase</strong> to cache them (oldest unused files auto-evict when full).
          </div>
        ) : (
          <div style={{ overflowX: 'auto' }}>
            <table style={{ width: '100%', borderCollapse: 'collapse', fontSize: 'var(--text-sm)' }}>
              <thead>
                <tr style={{ textAlign: 'left', color: 'var(--muted)', borderBottom: '1px solid var(--border)' }}>
                  <th style={{ padding: '8px 10px' }}>File</th>
                  <th style={{ padding: '8px 10px' }}>State</th>
                  <th style={{ padding: '8px 10px' }}>Size</th>
                  <th style={{ padding: '8px 10px' }}>Last Accessed (LRU)</th>
                  <th style={{ padding: '8px 10px' }}>Actions</th>
                </tr>
              </thead>
              <tbody>
                {fbItems.map((item) => (
                  <tr key={item.id} style={{ borderBottom: '1px solid var(--border)' }}>
                    <td style={{ padding: '8px 10px', fontWeight: 600 }}>
                      <div>{item.name}</div>
                      {item.objectKey && (
                        <div style={{ fontFamily: 'monospace', fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                          {item.objectKey}
                        </div>
                      )}
                    </td>
                    <td style={{ padding: '8px 10px' }}>
                      <StatusPill tone={item.objectKey ? 'ok' : 'warn'}>
                        {item.objectKey ? 'Verified in Filebase' : 'Pending Agent Sync'}
                      </StatusPill>
                    </td>
                    <td style={{ padding: '8px 10px' }}>{formatBytes(item.size || 0)}</td>
                    <td style={{ padding: '8px 10px', color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>
                      {item.lastAccessedAt
                        ? formatTime(item.lastAccessedAt)
                        : item.pinRequestedAt
                          ? `Requested ${formatTime(item.pinRequestedAt)}`
                          : '—'}
                    </td>
                    <td style={{ padding: '8px 10px' }}>
                      <div style={{ display: 'flex', gap: 6 }}>
                        {!item.objectKey && (
                          <Button
                            variant="secondary"
                            size="sm"
                            disabled={syncingPinId !== null}
                            onClick={() => handleSyncPendingItem(item)}
                          >
                            <RefreshCw size={13} />
                            <span>{syncingPinId === item.id ? 'Syncing...' : 'Sync Now'}</span>
                          </Button>
                        )}
                        {item.objectKey && (
                          <Button
                            variant="secondary"
                            size="sm"
                            onClick={() => handleFilebaseDownload(item)}
                          >
                            <Download size={13} />
                            <span>Fetch</span>
                          </Button>
                        )}
                        <Button
                          variant="secondary"
                          size="sm"
                          onClick={() => handleFilebaseEvict(item)}
                        >
                          <Trash2 size={13} />
                          <span>{item.objectKey ? 'Evict' : 'Unpin'}</span>
                        </Button>
                      </div>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Card>
    </div>
  );
};
