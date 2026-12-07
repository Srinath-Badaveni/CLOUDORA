import React, { useCallback, useEffect, useState } from 'react';
import {
  Activity, AlertTriangle, ArrowRight, CheckCircle2, Cloud, Database, Download,
  HardDrive, KeyRound, Layers, Pause, Play, Plus, RefreshCw, Server, ShieldCheck, Sliders, Trash2, Unplug, Wifi, WifiOff,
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

interface GoogleDriveAccountDto {
  id: string;
  email: string;
  label: string;
  enabled: boolean;
  mode: 'staging' | 'lru_cache' | 'important_only' | 'emergency' | 'disabled';
  priority: number;
  status: string;
  limitBytes: number;
  reservedScratchBytes: number;
  pinnedBytes: number;
  pinnedCount: number;
  lruBytes: number;
  lruCount: number;
  thumbPackBytes: number;
  stagingBytes: number;
  trackedUsedBytes: number;
  driveReportedUsedBytes: number;
  freeUsableBytes: number;
  lastError?: string | null;
}

interface ProviderControlDto {
  provider: string;
  configured: boolean;
  systemConfigured: boolean;
  hasCustomCredentials: boolean;
  disconnected: boolean;
  enabled: boolean;
  mode: 'staging' | 'lru_cache' | 'important_only' | 'emergency' | 'disabled';
  priority: number;
  budgetBytes: number;
  autoDeleteAfterAck: boolean;
  customMeta?: { endpoint: string; region: string; bucket: string } | null;
}

interface UsageSummary {
  gdrive?: {
    oauthConfigured: boolean;
    hasUserOAuthApp?: boolean;
    redirectUri?: string;
    accountCount: number;
    activeAccountCount: number;
    stagingBytes: number;
    stagingJobs: number;
    totalLimitBytes: number;
    totalPinnedBytes: number;
    totalLruBytes: number;
    totalFreeBytes: number;
    accounts: GoogleDriveAccountDto[];
  };
  providerControls?: Record<string, ProviderControlDto>;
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
    primaryProvider?: 'gdrive' | 'tigris' | 'dbbyte' | 'filebase';
    nextOfflineProvider: string | null;
    totalIndexedFiles: number;
    month: string;
  };
  retentionDays?: number;
  warnings: string[];
}

const PROVIDER_LABELS: Record<string, string> = {
  gdrive: 'Google Drive Pool',
  tigris: 'Tigris (Staging)',
  dbbyte: 'DBByte (Overflow)',
  filebase: 'Filebase (LRU)',
  b2_emergency: 'Backblaze B2 (Emergency)',
  b2: 'Backblaze B2 (Video Cache)',
};

const MODE_LABELS: Record<string, string> = {
  staging: 'Staging (Auto-Delete on ACK)',
  lru_cache: 'Auto LRU Cache (Protect Important)',
  important_only: 'Important / Pinned Only',
  emergency: 'Emergency Fallback Only',
  disabled: 'Disabled / Paused',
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
  const [showDriveTokenForm, setShowDriveTokenForm] = useState(false);
  const [showDriveOAuthSetup, setShowDriveOAuthSetup] = useState(false);
  const [driveOAuthForm, setDriveOAuthForm] = useState({
    clientId: '',
    clientSecret: '',
    redirectUri: typeof window !== 'undefined' ? `${window.location.origin}/api/cloud/google-drive/callback` : '',
  });
  const [driveTokenForm, setDriveTokenForm] = useState({
    email: '',
    label: '',
    refreshToken: '',
    clientId: '',
    clientSecret: '',
    mode: 'lru_cache',
  });
  const [editingProvider, setEditingProvider] = useState<string | null>(null);
  const [s3CredForm, setS3CredForm] = useState({
    endpoint: '',
    region: '',
    bucket: '',
    accessKeyId: '',
    secretAccessKey: '',
    budgetGb: '',
    mode: 'staging',
    priority: '2',
  });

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

  const handleSwitchPrimary = async (primaryProvider: 'gdrive' | 'tigris' | 'dbbyte' | 'filebase') => {
    setSwitchingPrimary(true);
    try {
      await apiFetch('/api/delivery/routing/primary', {
        method: 'POST',
        body: JSON.stringify({ primaryProvider }),
      });
      const label =
        primaryProvider === 'gdrive'
          ? 'Google Drive Pool'
          : primaryProvider === 'dbbyte'
            ? 'DBByte'
            : primaryProvider === 'filebase'
              ? 'Filebase'
              : 'Tigris';
      showToast(`Switched Primary (Tier 1) routing to ${label}`, 'ok');
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to switch primary provider', 'danger');
    } finally {
      setSwitchingPrimary(false);
    }
  };

  const handleUpdateS3Control = async (provider: string, patch: Record<string, unknown>, msg?: string) => {
    try {
      await apiFetch(`/api/cloud/providers/${encodeURIComponent(provider)}`, {
        method: 'PATCH',
        body: JSON.stringify(patch),
      });
      showToast(msg || `Updated ${PROVIDER_LABELS[provider] || provider}`, 'ok');
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to update provider settings', 'danger');
    }
  };

  const handleDisconnectS3 = async (provider: string) => {
    try {
      await apiFetch(`/api/cloud/providers/${encodeURIComponent(provider)}`, { method: 'DELETE' });
      showToast(`Disconnected ${PROVIDER_LABELS[provider] || provider}`, 'ok');
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to disconnect provider', 'danger');
    }
  };

  const handleTestS3 = async (provider: string) => {
    try {
      await apiFetch(`/api/cloud/providers/${encodeURIComponent(provider)}/test`, { method: 'POST' });
      showToast(`${PROVIDER_LABELS[provider] || provider} reachable & credentials verified`, 'ok');
    } catch (err: any) {
      showToast(err?.message || 'Connection test failed', 'danger');
    }
  };

  const handleSaveS3Credentials = async (ev: React.FormEvent, provider: string, useSystem = false) => {
    ev.preventDefault();
    try {
      const budgetBytes =
        s3CredForm.budgetGb && Number(s3CredForm.budgetGb) > 0
          ? Math.round(Number(s3CredForm.budgetGb) * 1024 * 1024 * 1024)
          : undefined;
      await apiFetch(`/api/cloud/providers/${encodeURIComponent(provider)}/connect`, {
        method: 'POST',
        body: JSON.stringify({
          useSystemCredentials: useSystem,
          endpoint: s3CredForm.endpoint,
          region: s3CredForm.region || 'auto',
          bucket: s3CredForm.bucket,
          accessKeyId: s3CredForm.accessKeyId,
          secretAccessKey: s3CredForm.secretAccessKey,
          keyId: s3CredForm.accessKeyId,
          applicationKey: s3CredForm.secretAccessKey,
          mode: s3CredForm.mode,
          priority: Number(s3CredForm.priority || 2),
          ...(budgetBytes ? { budgetBytes } : {}),
        }),
      });
      showToast(`Connected ${PROVIDER_LABELS[provider] || provider}`, 'ok');
      setEditingProvider(null);
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to connect provider credentials', 'danger');
    }
  };

  const handleStartGoogleOAuth = async () => {
    try {
      const origin = window.location.origin;
      const res = await apiFetch<{ authUrl: string }>(
        `/api/cloud/google-drive/auth-url?origin=${encodeURIComponent(origin)}`
      );
      window.location.href = res.authUrl;
    } catch (err: any) {
      showToast('Paste your free Google OAuth Client ID & Secret once to login directly with Google', 'info');
      setShowDriveOAuthSetup(true);
    }
  };

  const handleSaveOAuthAndLogin = async (ev: React.FormEvent) => {
    ev.preventDefault();
    try {
      await apiFetch('/api/cloud/google-drive/oauth-app', {
        method: 'POST',
        body: JSON.stringify(driveOAuthForm),
      });
      showToast('OAuth App saved! Redirecting to Google Sign-In...', 'ok');
      setShowDriveOAuthSetup(false);
      await handleStartGoogleOAuth();
    } catch (err: any) {
      showToast(err?.message || 'Failed to save Google OAuth App', 'danger');
    }
  };

  const handleConnectDriveToken = async (ev: React.FormEvent) => {
    ev.preventDefault();
    try {
      await apiFetch('/api/cloud/google-drive/connect-token', {
        method: 'POST',
        body: JSON.stringify(driveTokenForm),
      });
      showToast('Google Drive account connected to pool!', 'ok');
      setShowDriveTokenForm(false);
      setDriveTokenForm({ email: '', label: '', refreshToken: '', clientId: '', clientSecret: '', mode: 'lru_cache' });
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to connect Google Drive token', 'danger');
    }
  };

  const handleUpdateDriveAccount = async (id: string, patch: Record<string, unknown>, msg?: string) => {
    try {
      await apiFetch(`/api/cloud/google-drive/accounts/${encodeURIComponent(id)}`, {
        method: 'PATCH',
        body: JSON.stringify(patch),
      });
      showToast(msg || 'Updated Google Drive account settings', 'ok');
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to update Google Drive account', 'danger');
    }
  };

  const handleRefreshDriveQuota = async (id: string) => {
    try {
      await apiFetch(`/api/cloud/google-drive/accounts/${encodeURIComponent(id)}/refresh-quota`, { method: 'POST' });
      showToast('Refreshed Google Drive storage quota', 'ok');
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to refresh Drive quota', 'danger');
    }
  };

  const handleEvictDriveLru = async (id: string) => {
    try {
      const res = await apiFetch<{ evictedCount: number; freedBytes: number }>(
        `/api/cloud/google-drive/accounts/${encodeURIComponent(id)}/evict`,
        { method: 'POST', body: JSON.stringify({ bytesToFree: 512 * 1024 * 1024 }) }
      );
      showToast(`LRU Evicted ${res.evictedCount} non-important file(s) (${formatBytes(res.freedBytes)})`, 'ok');
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'LRU eviction failed', 'danger');
    }
  };

  const handleDisconnectDrive = async (id: string) => {
    try {
      await apiFetch(`/api/cloud/google-drive/accounts/${encodeURIComponent(id)}`, { method: 'DELETE' });
      showToast('Disconnected Google Drive account (files remain safely on Agent phone)', 'ok');
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to disconnect Google Drive', 'danger');
    }
  };

  const renderS3Controls = (providerKey: 'tigris' | 'dbbyte' | 'filebase' | 'b2_emergency') => {
    const ctrl = usage?.providerControls?.[providerKey];
    const isEditing = editingProvider === providerKey;
    return (
      <div
        style={{
          marginTop: 12,
          paddingTop: 10,
          borderTop: '1px solid var(--border)',
          display: 'flex',
          flexDirection: 'column',
          gap: 8,
          fontSize: 'var(--text-xs)',
        }}
      >
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
          <span style={{ color: 'var(--muted)' }}>Behavior Role</span>
          <select
            className="c-input"
            style={{ padding: '4px 8px', fontSize: 'var(--text-xs)', minHeight: 28, width: 'auto' }}
            value={ctrl?.disconnected ? 'disabled' : (ctrl?.mode || 'staging')}
            onChange={(e) => handleUpdateS3Control(providerKey, { mode: e.target.value })}
          >
            <option value="staging">{MODE_LABELS.staging}</option>
            <option value="lru_cache">{MODE_LABELS.lru_cache}</option>
            <option value="important_only">{MODE_LABELS.important_only}</option>
            <option value="emergency">{MODE_LABELS.emergency}</option>
            <option value="disabled">{MODE_LABELS.disabled}</option>
          </select>
        </div>

        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
          <span style={{ color: 'var(--muted)' }}>
            Priority #{ctrl?.priority ?? '-'} · {ctrl?.hasCustomCredentials ? 'Custom Keys' : ctrl?.systemConfigured ? 'Env Keys' : 'Unconfigured'}
          </span>
          <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
            <Button
              variant="secondary"
              size="sm"
              onClick={() => {
                if (isEditing) {
                  setEditingProvider(null);
                } else {
                  setEditingProvider(providerKey);
                  setS3CredForm({
                    endpoint: ctrl?.customMeta?.endpoint || '',
                    region: ctrl?.customMeta?.region || 'auto',
                    bucket: ctrl?.customMeta?.bucket || '',
                    accessKeyId: '',
                    secretAccessKey: '',
                    budgetGb: ctrl?.budgetBytes ? String(Math.round((ctrl.budgetBytes / (1024 ** 3)) * 10) / 10) : '',
                    mode: ctrl?.mode || 'staging',
                    priority: String(ctrl?.priority ?? 2),
                  });
                }
              }}
            >
              <Sliders size={12} />
              <span>{isEditing ? 'Close' : ctrl?.configured ? 'Configure' : 'Connect'}</span>
            </Button>
            {ctrl?.configured && (
              <Button variant="secondary" size="sm" onClick={() => handleTestS3(providerKey)}>
                <CheckCircle2 size={12} />
                <span>Test</span>
              </Button>
            )}
            {ctrl?.enabled ? (
              <Button variant="secondary" size="sm" onClick={() => handleDisconnectS3(providerKey)}>
                <Unplug size={12} />
                <span>Disconnect</span>
              </Button>
            ) : (
              ctrl?.systemConfigured && (
                <Button
                  variant="secondary"
                  size="sm"
                  onClick={(e) => handleSaveS3Credentials(e, providerKey, true)}
                >
                  <Play size={12} />
                  <span>Reconnect Env</span>
                </Button>
              )
            )}
          </div>
        </div>

        {isEditing && (
          <form
            onSubmit={(e) => handleSaveS3Credentials(e, providerKey, false)}
            style={{
              display: 'flex',
              flexDirection: 'column',
              gap: 6,
              padding: 10,
              borderRadius: 8,
              border: '1px solid var(--border)',
              background: 'var(--bg-subtle, rgba(128,128,128,0.06))',
            }}
          >
            <input
              className="c-input"
              placeholder="S3 Endpoint (e.g. https://fly.storage.tigris.dev)"
              value={s3CredForm.endpoint}
              onChange={(e) => setS3CredForm((f) => ({ ...f, endpoint: e.target.value }))}
              required
            />
            <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 6 }}>
              <input
                className="c-input"
                placeholder="Region (e.g. auto)"
                value={s3CredForm.region}
                onChange={(e) => setS3CredForm((f) => ({ ...f, region: e.target.value }))}
              />
              <input
                className="c-input"
                placeholder="Bucket name"
                value={s3CredForm.bucket}
                onChange={(e) => setS3CredForm((f) => ({ ...f, bucket: e.target.value }))}
                required
              />
            </div>
            <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 6 }}>
              <input
                className="c-input"
                placeholder={providerKey === 'b2_emergency' ? 'B2 Key ID' : 'Access Key ID'}
                value={s3CredForm.accessKeyId}
                onChange={(e) => setS3CredForm((f) => ({ ...f, accessKeyId: e.target.value }))}
                required
              />
              <input
                className="c-input"
                type="password"
                placeholder={providerKey === 'b2_emergency' ? 'B2 Application Key' : 'Secret Access Key'}
                value={s3CredForm.secretAccessKey}
                onChange={(e) => setS3CredForm((f) => ({ ...f, secretAccessKey: e.target.value }))}
                required
              />
            </div>
            <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 6 }}>
              <input
                className="c-input"
                type="number"
                step="0.5"
                min="0.5"
                placeholder="Max Quota (GB)"
                value={s3CredForm.budgetGb}
                onChange={(e) => setS3CredForm((f) => ({ ...f, budgetGb: e.target.value }))}
              />
              <input
                className="c-input"
                type="number"
                min="1"
                max="100"
                placeholder="Priority (1=first)"
                value={s3CredForm.priority}
                onChange={(e) => setS3CredForm((f) => ({ ...f, priority: e.target.value }))}
              />
            </div>
            <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 6 }}>
              {ctrl?.systemConfigured && (
                <Button
                  type="button"
                  variant="secondary"
                  size="sm"
                  onClick={(e) => handleSaveS3Credentials(e, providerKey, true)}
                >
                  Use Server Env
                </Button>
              )}
              <Button type="submit" variant="primary" size="sm">
                Save &amp; Connect
              </Button>
            </div>
          </form>
        )}
      </div>
    );
  };

  const onlineDevices = devices.filter((d) => d.status === 'online');
  const activeJobs = jobs.filter(
    (j) => !['COMPLETED', 'CLEANED_UP', 'FAILED_PERMANENT', 'EXPIRED'].includes(j.status)
  );
  const primaryProvider: 'gdrive' | 'tigris' | 'dbbyte' | 'filebase' =
    usage?.routing?.primaryProvider === 'gdrive'
      ? 'gdrive'
      : usage?.routing?.primaryProvider === 'dbbyte'
        ? 'dbbyte'
        : usage?.routing?.primaryProvider === 'filebase'
          ? 'filebase'
          : 'tigris';
  const tierOrder: ('gdrive' | 'tigris' | 'dbbyte' | 'filebase')[] =
    primaryProvider === 'gdrive'
      ? ['gdrive', 'tigris', 'dbbyte', 'filebase']
      : primaryProvider === 'dbbyte'
        ? ['dbbyte', 'tigris', 'filebase']
        : primaryProvider === 'filebase'
          ? ['filebase', 'tigris', 'dbbyte']
          : ['tigris', 'dbbyte', 'filebase'];
  const nextProviderKey = usage?.routing?.nextOfflineProvider || null;
  const nextProviderLabel = nextProviderKey ? PROVIDER_LABELS[nextProviderKey] || nextProviderKey : 'None available';

  const totalCloudBudget =
    (usage?.gdrive?.totalLimitBytes || 0) +
    (usage?.tigris.configured ? usage.tigris.budgetBytes : 0) +
    (usage?.dbbyte.configured ? usage.dbbyte.budgetBytes : 0) +
    (usage?.filebase.configured ? usage.filebase.budgetBytes : 0) +
    (usage?.b2?.configured ? usage.b2.budgetBytes : 0);

  const totalCloudUsed =
    (usage?.gdrive?.totalPinnedBytes || 0) +
    (usage?.gdrive?.totalLruBytes || 0) +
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
                variant={primaryProvider === 'gdrive' ? 'primary' : 'secondary'}
                size="sm"
                disabled={switchingPrimary || !(usage?.gdrive?.activeAccountCount)}
                onClick={() => handleSwitchPrimary('gdrive')}
              >
                Google Drive Primary
              </Button>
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
            const label =
              tier === 'gdrive'
                ? 'Google Drive Pool'
                : tier === 'tigris'
                  ? 'Tigris'
                  : tier === 'dbbyte'
                    ? 'DBByte'
                    : 'Filebase LRU';
            const role = idx === 0 ? 'Primary' : idx === 1 ? 'Overflow' : 'Tier 3';
            const remBytes =
              tier === 'gdrive'
                ? usage?.gdrive?.totalFreeBytes || 0
                : usage?.[tier]?.remainingBytes || 0;
            const isConf =
              tier === 'gdrive'
                ? Boolean(usage?.gdrive?.activeAccountCount)
                : Boolean(usage?.[tier]?.configured);
            return (
              <React.Fragment key={tier}>
                <ArrowRight size={14} style={{ color: 'var(--muted)' }} />
                <StatusPill
                  tone={
                    nextProviderKey === tier
                      ? 'accent'
                      : isConf
                        ? 'ok'
                        : 'warn'
                  }
                >
                  {idx + 2}. {label} ({role}: {formatBytes(remBytes)} left)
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

      {/* Multi-Google-Drive Pool (Important-Protected + Auto-LRU) */}
      <Card>
        <div
          style={{
            display: 'flex',
            flexWrap: 'wrap',
            alignItems: 'center',
            justifyContent: 'space-between',
            gap: 10,
            marginBottom: 12,
          }}
        >
          <div>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontWeight: 700 }}>
              <ShieldCheck size={18} />
              <span>Google Drive Pool (No Card · Important-Protected LRU)</span>
              <StatusPill tone={(usage?.gdrive?.activeAccountCount || 0) > 0 ? 'ok' : 'warn'}>
                {usage?.gdrive?.activeAccountCount || 0} / {usage?.gdrive?.accountCount || 0} Active
              </StatusPill>
            </div>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginTop: 4 }}>
              Stores thumbnails, Important files (never LRU-evicted), auto-LRU cache, and a reserved scratch relay slot (0 file bytes on Render).
            </div>
            {(usage?.gdrive?.redirectUri || typeof window !== 'undefined') && (
              <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap', fontSize: 'var(--text-xs)', color: 'var(--muted)', marginTop: 4 }}>
                <span>Google OAuth Redirect URI:</span>
                <code>{usage?.gdrive?.redirectUri || `${window.location.origin}/api/cloud/google-drive/callback`}</code>
                <Button
                  type="button"
                  variant="secondary"
                  size="sm"
                  onClick={() => {
                    const uri = usage?.gdrive?.redirectUri || `${window.location.origin}/api/cloud/google-drive/callback`;
                    navigator.clipboard?.writeText(uri);
                    showToast('Copied Google OAuth Redirect URI', 'ok');
                  }}
                >
                  Copy
                </Button>
              </div>
            )}
          </div>

          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
            <Button variant="primary" size="sm" onClick={handleStartGoogleOAuth}>
              <Plus size={14} />
              <span>Login with Google Drive</span>
            </Button>
            <Button variant="secondary" size="sm" onClick={() => setShowDriveOAuthSetup((v) => !v)}>
              <Sliders size={14} />
              <span>{showDriveOAuthSetup ? 'Hide OAuth Setup' : 'OAuth Setup'}</span>
            </Button>
            <Button variant="secondary" size="sm" onClick={() => setShowDriveTokenForm((v) => !v)}>
              <KeyRound size={14} />
              <span>{showDriveTokenForm ? 'Hide Token Form' : 'Paste Token'}</span>
            </Button>
          </div>
        </div>

        {showDriveOAuthSetup && (
          <form
            onSubmit={handleSaveOAuthAndLogin}
            style={{
              display: 'flex',
              flexDirection: 'column',
              gap: 8,
              padding: 12,
              marginBottom: 12,
              borderRadius: 10,
              border: '1px solid var(--border)',
              background: 'var(--bg-subtle, rgba(128,128,128,0.06))',
            }}
          >
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              One-time setup (free, no card): In Google Cloud Console (External → Publish App "In Production"), add this Authorized Redirect URI, paste Client ID + Secret, and click <strong>Save &amp; Login with Google</strong>:
            </div>
            <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
              <input
                className="c-input"
                value={driveOAuthForm.redirectUri}
                onChange={(e) => setDriveOAuthForm((f) => ({ ...f, redirectUri: e.target.value }))}
                placeholder="Authorized Redirect URI"
                required
              />
              <Button
                type="button"
                variant="secondary"
                size="sm"
                onClick={() => {
                  navigator.clipboard?.writeText(driveOAuthForm.redirectUri);
                  showToast('Copied Redirect URI', 'ok');
                }}
              >
                Copy URI
              </Button>
            </div>
            <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(200px, 1fr))', gap: 8 }}>
              <input
                className="c-input"
                required
                placeholder="Google OAuth Client ID (...apps.googleusercontent.com)"
                value={driveOAuthForm.clientId}
                onChange={(e) => setDriveOAuthForm((f) => ({ ...f, clientId: e.target.value }))}
              />
              <input
                className="c-input"
                type="password"
                required
                placeholder="Google OAuth Client Secret (GOCSPX-...)"
                value={driveOAuthForm.clientSecret}
                onChange={(e) => setDriveOAuthForm((f) => ({ ...f, clientSecret: e.target.value }))}
              />
            </div>
            <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
              <Button type="submit" variant="primary" size="sm">
                Save &amp; Login with Google
              </Button>
            </div>
          </form>
        )}

        {(usage?.gdrive?.accountCount || 0) > 0 && (
          <div style={{ marginBottom: 12 }}>
            <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 'var(--text-xs)', marginBottom: 4 }}>
              <span>
                Important Pinned: <strong>{formatBytes(usage?.gdrive?.totalPinnedBytes || 0)}</strong> · Auto-LRU:{' '}
                <strong>{formatBytes(usage?.gdrive?.totalLruBytes || 0)}</strong>
              </span>
              <span>
                <strong>{formatBytes(usage?.gdrive?.totalFreeBytes || 0)}</strong> usable free of{' '}
                {formatBytes(usage?.gdrive?.totalLimitBytes || 0)}
              </span>
            </div>
            <ProgressBar
              percent={pct(
                (usage?.gdrive?.totalPinnedBytes || 0) + (usage?.gdrive?.totalLruBytes || 0),
                usage?.gdrive?.totalLimitBytes || 1
              )}
            />
          </div>
        )}

        {showDriveTokenForm && (
          <form
            onSubmit={handleConnectDriveToken}
            style={{
              display: 'flex',
              flexDirection: 'column',
              gap: 8,
              padding: 12,
              marginBottom: 12,
              borderRadius: 10,
              border: '1px solid var(--border)',
              background: 'var(--bg-subtle, rgba(128,128,128,0.06))',
            }}
          >
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              Connect any Google account directly with your OAuth Refresh Token (scope: <code>drive.file</code>).
            </div>
            <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(180px, 1fr))', gap: 8 }}>
              <input
                className="c-input"
                placeholder="Google Email (e.g. drive1@gmail.com)"
                value={driveTokenForm.email}
                onChange={(e) => setDriveTokenForm((f) => ({ ...f, email: e.target.value }))}
              />
              <input
                className="c-input"
                placeholder="Label (e.g. Primary 15GB)"
                value={driveTokenForm.label}
                onChange={(e) => setDriveTokenForm((f) => ({ ...f, label: e.target.value }))}
              />
              <select
                className="c-input"
                value={driveTokenForm.mode}
                onChange={(e) => setDriveTokenForm((f) => ({ ...f, mode: e.target.value }))}
              >
                <option value="lru_cache">{MODE_LABELS.lru_cache}</option>
                <option value="staging">{MODE_LABELS.staging}</option>
                <option value="important_only">{MODE_LABELS.important_only}</option>
              </select>
            </div>
            <input
              className="c-input"
              type="password"
              required
              placeholder="Google OAuth2 Refresh Token"
              value={driveTokenForm.refreshToken}
              onChange={(e) => setDriveTokenForm((f) => ({ ...f, refreshToken: e.target.value }))}
            />
            <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 8 }}>
              <input
                className="c-input"
                placeholder="Custom Client ID (optional if set on server)"
                value={driveTokenForm.clientId}
                onChange={(e) => setDriveTokenForm((f) => ({ ...f, clientId: e.target.value }))}
              />
              <input
                className="c-input"
                type="password"
                placeholder="Custom Client Secret (optional if set on server)"
                value={driveTokenForm.clientSecret}
                onChange={(e) => setDriveTokenForm((f) => ({ ...f, clientSecret: e.target.value }))}
              />
            </div>
            <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
              <Button type="submit" variant="primary" size="sm">
                Save &amp; Connect Drive Account
              </Button>
            </div>
          </form>
        )}

        {(usage?.gdrive?.accounts?.length || 0) === 0 ? (
          <div style={{ fontSize: 'var(--text-sm)', color: 'var(--muted)' }}>
            No Google Drive accounts connected yet. Connect 1+ Google accounts (15 GB free each, zero card) for thumbnails, Important pins, and zero-Render direct transfers.
          </div>
        ) : (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
            {usage?.gdrive?.accounts.map((acc) => (
              <div
                key={acc.id}
                style={{
                  display: 'flex',
                  flexWrap: 'wrap',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 10,
                  padding: 10,
                  borderRadius: 10,
                  border: '1px solid var(--border)',
                }}
              >
                <div style={{ minWidth: 220 }}>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 6, fontWeight: 600 }}>
                    <span>{acc.label || acc.email}</span>
                    <StatusPill tone={acc.enabled && acc.status === 'connected' ? 'ok' : 'warn'}>
                      {!acc.enabled ? 'Paused' : acc.status}
                    </StatusPill>
                  </div>
                  <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginTop: 2 }}>
                    {acc.email} · {formatBytes(acc.freeUsableBytes)} free / {formatBytes(acc.limitBytes)} (Reserved scratch: {formatBytes(acc.reservedScratchBytes)})
                  </div>
                  <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                    Pinned Important: {acc.pinnedCount} ({formatBytes(acc.pinnedBytes)}) · Auto-LRU: {acc.lruCount} ({formatBytes(acc.lruBytes)})
                  </div>
                </div>

                <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                  <select
                    className="c-input"
                    style={{ padding: '4px 8px', fontSize: 'var(--text-xs)', minHeight: 28, width: 'auto' }}
                    value={acc.mode}
                    onChange={(e) => handleUpdateDriveAccount(acc.id, { mode: e.target.value })}
                  >
                    <option value="lru_cache">{MODE_LABELS.lru_cache}</option>
                    <option value="staging">{MODE_LABELS.staging}</option>
                    <option value="important_only">{MODE_LABELS.important_only}</option>
                    <option value="emergency">{MODE_LABELS.emergency}</option>
                    <option value="disabled">{MODE_LABELS.disabled}</option>
                  </select>
                  <Button
                    variant="secondary"
                    size="sm"
                    onClick={() => handleUpdateDriveAccount(acc.id, { enabled: !acc.enabled })}
                  >
                    {acc.enabled ? <Pause size={12} /> : <Play size={12} />}
                    <span>{acc.enabled ? 'Pause' : 'Resume'}</span>
                  </Button>
                  <Button variant="secondary" size="sm" onClick={() => handleRefreshDriveQuota(acc.id)}>
                    <RefreshCw size={12} />
                    <span>Quota</span>
                  </Button>
                  <Button variant="secondary" size="sm" onClick={() => handleEvictDriveLru(acc.id)}>
                    <Trash2 size={12} />
                    <span>Evict LRU</span>
                  </Button>
                  <Button variant="danger" size="sm" onClick={() => handleDisconnectDrive(acc.id)}>
                    <Unplug size={12} />
                    <span>Disconnect</span>
                  </Button>
                </div>
              </div>
            ))}
          </div>
        )}
      </Card>

      {/* 4 Existing S3 Provider Cards with Full Connect/Disconnect/Behavior Control */}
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
          {renderS3Controls('tigris')}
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
          {renderS3Controls('dbbyte')}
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
          {renderS3Controls('filebase')}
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
          {renderS3Controls('b2_emergency')}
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
