import React, { useCallback, useEffect, useState } from 'react';
import {
  Activity, AlertTriangle, CheckCircle2, Cloud, Copy, Database, Download,
  HardDrive, KeyRound, Layers, Pause, Play, Plus, RefreshCw, Server, ShieldCheck,
  Sliders, Trash2, Unplug, Wifi, WifiOff,
} from 'lucide-react';
import { apiFetch, formatBytes, formatTime } from '../api/client';
import { BottomSheet } from '../components/BottomSheet';
import { Button } from '../components/Button';
import { Card, StatusPill } from '../components/Card';
import { Chip, SegmentedControl } from '../components/Chip';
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
  mode: 'staging' | 'lru_cache' | 'important_only' | 'video_cache' | 'agent_retrieve' | 'drop' | 'emergency' | 'disabled';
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
  mode: 'staging' | 'lru_cache' | 'important_only' | 'video_cache' | 'agent_retrieve' | 'drop' | 'emergency' | 'disabled';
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
    zeroRenderOnlineUploads?: boolean;
    renderRelayDisabled?: boolean;
    hasLruCacheProvider?: boolean;
    videoCacheAllowed?: boolean;
    nextOfflineProvider: string | null;
    totalIndexedFiles: number;
    month: string;
  };
  retentionDays?: number;
  warnings: string[];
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

type S3ProviderKey = 'tigris' | 'dbbyte' | 'filebase' | 'b2_emergency';
type PageTab = 'clouds' | 'gdrive' | 'activity';
type DriveConnectMode = 'oauth' | 'setup' | 'token';

const PROVIDER_LABELS: Record<string, string> = {
  gdrive: 'Google Drive Pool',
  tigris: 'Tigris',
  dbbyte: 'DBByte',
  filebase: 'Filebase',
  b2_emergency: 'Backblaze B2',
  b2: 'Backblaze B2',
};

const MODE_LABELS: Record<string, string> = {
  staging: 'Staging Only (Delete After Delivery)',
  lru_cache: 'Cache & Thumbnails (Auto LRU)',
  important_only: 'Save Important / Pinned Only (Permanent)',
  video_cache: 'Video Cache (Fast-Start & Streaming)',
  agent_retrieve: 'Retrieve from Mobile Agent (Auto LRU)',
  drop: 'Cloudora Drop Only (Direct Sharing)',
  emergency: 'Emergency Fallback Only',
  disabled: 'Blocked / Disabled (Never Use)',
};

const MODE_SHORT: Record<string, string> = {
  staging: 'Staging',
  lru_cache: 'Cache & Thumbs',
  important_only: 'Pinned Safe',
  video_cache: 'Video Cache',
  agent_retrieve: 'Agent Retrieve',
  drop: 'Cloudora Drop',
  emergency: 'Emergency',
  disabled: 'Blocked',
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

function getGoogleDriveCallbackUri(): string {
  if (typeof window === 'undefined') return '';
  const apiOrigin = (import.meta.env.VITE_API_BASE_URL || window.location.origin).replace(/\/+$/, '');
  return `${apiOrigin}/api/cloud/google-drive/callback`;
}

function jobTone(status: string): 'ok' | 'warn' | 'danger' | 'accent' {
  if (status === 'COMPLETED' || status === 'CLEANED_UP') return 'ok';
  if (status === 'FAILED_PERMANENT') return 'danger';
  if (status === 'FAILED_RETRYABLE' || status === 'EXPIRED') return 'warn';
  return 'accent';
}

interface FlowLogDto {
  id: string;
  direction: string;
  stage: string;
  provider: string;
  account_label: string;
  role: string;
  device_id: string;
  file_id: string;
  file_name?: string;
  size_bytes: number;
  duration_ms: number;
  status: string;
  detail: string;
  created_at: string;
}

function flowDirectionLabel(dir: string): string {
  switch (dir) {
    case 'agent_to_cloud':
      return 'Agent → Cloud';
    case 'cloud_to_client':
      return 'Cloud → Client';
    case 'cloud_to_agent':
      return 'Cloud → Agent';
    case 'client_to_cloud':
      return 'Client → Cloud';
    case 'agent_to_client_ws':
      return 'Agent → WS Relay';
    default:
      return dir || 'Transfer';
  }
}

export const CloudServicesPage: React.FC<Props> = ({ devices, onReload }) => {
  const { showToast } = useToast();
  const [usage, setUsage] = useState<UsageSummary | null>(null);
  const [jobs, setJobs] = useState<DeliveryJob[]>([]);
  const [fbItems, setFbItems] = useState<FilebaseCachedItem[]>([]);
  const [flowLogs, setFlowLogs] = useState<FlowLogDto[]>([]);
  const [clearingFlowLogs, setClearingFlowLogs] = useState(false);
  const [loading, setLoading] = useState(true);
  const [cleaning, setCleaning] = useState(false);
  const [syncingPinId, setSyncingPinId] = useState<string | null>(null);
  const [switchingPrimary, setSwitchingPrimary] = useState(false);
  const [livePolling, setLivePolling] = useState(true);
  const [lastUpdated, setLastUpdated] = useState<Date | null>(null);

  const [activeTab, setActiveTab] = useState<PageTab>('clouds');
  const [managingS3, setManagingS3] = useState<S3ProviderKey | null>(null);
  const [managingDriveId, setManagingDriveId] = useState<string | null>(null);
  const [driveConnectOpen, setDriveConnectOpen] = useState(false);
  const [driveConnectTab, setDriveConnectTab] = useState<DriveConnectMode>('oauth');
  const [showS3CredInputs, setShowS3CredInputs] = useState(false);

  const [driveOAuthForm, setDriveOAuthForm] = useState({
    clientId: '',
    clientSecret: '',
    redirectUri: getGoogleDriveCallbackUri(),
  });
  const [driveTokenForm, setDriveTokenForm] = useState({
    email: '',
    label: '',
    refreshToken: '',
    clientId: '',
    clientSecret: '',
    mode: 'lru_cache',
  });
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
      const [uRes, jRes, fbRes, flowRes] = await Promise.all([
        apiFetch<UsageSummary>('/api/delivery/usage'),
        apiFetch<{ jobs: DeliveryJob[] }>('/api/delivery/jobs'),
        apiFetch<{ items: FilebaseCachedItem[] }>('/api/delivery/filebase/cached'),
        apiFetch<{ logs: FlowLogDto[] }>('/api/cloud/flow-logs?limit=100').catch(() => ({ logs: [] })),
      ]);
      setUsage(uRes);
      setJobs(jRes.jobs || []);
      setFbItems(fbRes.items || []);
      setFlowLogs(flowRes.logs || []);
      setLastUpdated(new Date());
    } catch (err: any) {
      if (!silent) showToast(err?.message || 'Failed to load cloud telemetry', 'danger');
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
        { method: 'POST', body: JSON.stringify({ purgeFailed }) }
      );
      if (purgeFailed) {
        showToast(`Cleared ${res.purgedFailed || 0} failed/stuck job(s)`, 'ok');
      } else {
        const total = (res.cleanedDelivered || 0) + (res.cleanedExpired || 0);
        showToast(`Cleaned ${total} expired/delivered object(s)`, 'ok');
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
      showToast(`Opened "${item.name}" from Filebase`, 'ok');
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
      showToast(`Removed "${item.name}" from Filebase`, 'ok');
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
    if (!dlResp.ok) return false;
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
      showToast(
        ok ? `Synced "${item.name}" to Filebase` : `"${item.name}" unavailable (Agent offline)`,
        ok ? 'ok' : 'danger'
      );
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
        synced > 0 ? `Synced ${synced}/${pending.length} pending file(s)` : 'Agent offline — cannot sync yet',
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
      showToast(`Primary routing set to ${PROVIDER_LABELS[primaryProvider] || primaryProvider}`, 'ok');
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to switch primary provider', 'danger');
    } finally {
      setSwitchingPrimary(false);
    }
  };

  const handleToggleZeroRenderUploads = async () => {
    setSwitchingPrimary(true);
    const nextVal = !(usage?.routing?.zeroRenderOnlineUploads !== false);
    try {
      await apiFetch('/api/delivery/routing/primary', {
        method: 'POST',
        body: JSON.stringify({ zeroRenderOnlineUploads: nextVal }),
      });
      showToast(
        nextVal
          ? 'Zero-Render Online Uploads enabled (Browser/Client upload straight to cloud -> Agent pulls)'
          : 'Zero-Render Online Uploads disabled (Online uploads stream through Render WS relay)',
        'ok'
      );
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to update upload routing', 'danger');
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
      setManagingS3(null);
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to disconnect provider', 'danger');
    }
  };

  const handlePurgeS3 = async (provider: string) => {
    const label = PROVIDER_LABELS[provider] || provider;
    if (!window.confirm(`Delete ALL stored files and cached objects in ${label}? Your phone originals remain untouched.`)) {
      return;
    }
    try {
      const res = await apiFetch<{ deletedCount: number; deletedBytes: number }>(
        `/api/cloud/providers/${encodeURIComponent(provider)}/purge`,
        { method: 'POST' }
      );
      showToast(`Deleted ${res.deletedCount || 0} object(s) (${formatBytes(res.deletedBytes || 0)}) from ${label}`, 'ok');
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || `Failed to delete data from ${label}`, 'danger');
    }
  };

  const handleTestS3 = async (provider: string) => {
    try {
      await apiFetch(`/api/cloud/providers/${encodeURIComponent(provider)}/test`, { method: 'POST' });
      showToast(`${PROVIDER_LABELS[provider] || provider} reachable & verified`, 'ok');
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
      setShowS3CredInputs(false);
      setManagingS3(null);
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to save provider credentials', 'danger');
    }
  };

  const handleStartGoogleOAuth = async () => {
    try {
      const origin = window.location.origin;
      const res = await apiFetch<{ authUrl: string }>(
        `/api/cloud/google-drive/auth-url?origin=${encodeURIComponent(origin)}`
      );
      const authUrl = new URL(res.authUrl);
      authUrl.searchParams.set('prompt', 'select_account consent');
      window.location.href = authUrl.toString();
    } catch {
      showToast('Paste your free Google OAuth Client ID & Secret once to enable Google Sign-In', 'info');
      setDriveConnectTab('setup');
      setDriveConnectOpen(true);
    }
  };

  const handleSaveOAuthAndLogin = async (ev: React.FormEvent) => {
    ev.preventDefault();
    try {
      await apiFetch('/api/cloud/google-drive/oauth-app', {
        method: 'POST',
        body: JSON.stringify(driveOAuthForm),
      });
      showToast('OAuth App saved — opening Google Sign-In...', 'ok');
      setDriveConnectOpen(false);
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
      showToast('Google Drive account added to pool', 'ok');
      setDriveConnectOpen(false);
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
      showToast(msg || 'Updated Google Drive account', 'ok');
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to update Google Drive account', 'danger');
    }
  };

  const handleRefreshDriveQuota = async (id: string) => {
    try {
      await apiFetch(`/api/cloud/google-drive/accounts/${encodeURIComponent(id)}/refresh-quota`, { method: 'POST' });
      showToast('Refreshed Google Drive quota', 'ok');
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
      showToast(`LRU evicted ${res.evictedCount} file(s) (${formatBytes(res.freedBytes)})`, 'ok');
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'LRU eviction failed', 'danger');
    }
  };

  const handleDisconnectDrive = async (id: string) => {
    try {
      await apiFetch(`/api/cloud/google-drive/accounts/${encodeURIComponent(id)}`, { method: 'DELETE' });
      showToast('Disconnected Google Drive account', 'ok');
      setManagingDriveId(null);
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to disconnect Google Drive', 'danger');
    }
  };

  const handlePurgeDrive = async (id: string, email: string) => {
    if (!window.confirm(`Delete ALL Cloudora files stored in Google Drive (${email})? Your phone originals remain untouched.`)) {
      return;
    }
    try {
      const res = await apiFetch<{ deletedCount: number; deletedBytes: number }>(
        `/api/cloud/google-drive/accounts/${encodeURIComponent(id)}/purge`,
        { method: 'POST' }
      );
      showToast(`Deleted ${res.deletedCount || 0} file(s) (${formatBytes(res.deletedBytes || 0)}) from Google Drive`, 'ok');
      await loadCloudState(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to delete Google Drive data', 'danger');
    }
  };

  const handleClearFlowLogs = async () => {
    setClearingFlowLogs(true);
    try {
      await apiFetch('/api/cloud/flow-logs', { method: 'DELETE' });
      setFlowLogs([]);
      showToast('Cleared data flow logs', 'ok');
    } catch (err: any) {
      showToast(err?.message || 'Failed to clear flow logs', 'danger');
    } finally {
      setClearingFlowLogs(false);
    }
  };

  const openS3Manage = (providerKey: S3ProviderKey, withCreds = false) => {
    const ctrl = usage?.providerControls?.[providerKey];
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
    setShowS3CredInputs(withCreds || !ctrl?.configured);
    setManagingS3(providerKey);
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
  const nextProviderKey = usage?.routing?.nextOfflineProvider || null;
  const nextProviderLabel = nextProviderKey ? PROVIDER_LABELS[nextProviderKey] || nextProviderKey : 'None';

  const gdriveUsed = (usage?.gdrive?.totalPinnedBytes || 0) + (usage?.gdrive?.totalLruBytes || 0);
  const gdriveLimit = usage?.gdrive?.totalLimitBytes || 0;
  const totalCloudBudget =
    gdriveLimit +
    (usage?.tigris.configured ? usage.tigris.budgetBytes : 0) +
    (usage?.dbbyte.configured ? usage.dbbyte.budgetBytes : 0) +
    (usage?.filebase.configured ? usage.filebase.budgetBytes : 0) +
    (usage?.b2?.configured ? usage.b2.budgetBytes : 0);
  const totalCloudUsed =
    gdriveUsed +
    (usage?.tigris.activeBytes || 0) +
    (usage?.dbbyte.activeBytes || 0) +
    (usage?.filebase.activeBytes || 0) +
    (usage?.b2?.activeBytes || 0);
  const totalCloudRemaining = Math.max(0, totalCloudBudget - totalCloudUsed);

  const managingDriveAcc = usage?.gdrive?.accounts.find((a) => a.id === managingDriveId) || null;
  const managingS3Ctrl = managingS3 ? usage?.providerControls?.[managingS3] : undefined;
  const defaultRedirectUri = getGoogleDriveCallbackUri();
  const frontendDefaultRedirectUri =
    typeof window !== 'undefined'
      ? `${window.location.origin}/api/cloud/google-drive/callback`
      : '';
  const savedRedirectUri = usage?.gdrive?.redirectUri || '';
  const redirectUri =
    savedRedirectUri && savedRedirectUri !== frontendDefaultRedirectUri
      ? savedRedirectUri
      : defaultRedirectUri;

  const s3Cards: Array<{
    key: S3ProviderKey;
    title: string;
    icon: React.ReactNode;
    configured: boolean;
    activeBytes: number;
    budgetBytes: number;
    remainingBytes: number;
    subline: string;
    statusLabel: string;
  }> = [
    {
      key: 'tigris',
      title: 'Tigris',
      icon: <Database size={16} />,
      configured: Boolean(usage?.tigris.configured),
      activeBytes: usage?.tigris.activeBytes || 0,
      budgetBytes: usage?.tigris.budgetBytes || 0,
      remainingBytes: usage?.tigris.remainingBytes || 0,
      subline: `A: ${(usage?.tigris.classARequests || 0).toLocaleString()} / ${(usage?.tigris.classALimit || 0).toLocaleString()} · B: ${(usage?.tigris.classBRequests || 0).toLocaleString()}`,
      statusLabel: primaryProvider === 'tigris' ? 'Primary' : 'Ready',
    },
    {
      key: 'dbbyte',
      title: 'DBByte',
      icon: <Server size={16} />,
      configured: Boolean(usage?.dbbyte.configured),
      activeBytes: usage?.dbbyte.activeBytes || 0,
      budgetBytes: usage?.dbbyte.budgetBytes || 0,
      remainingBytes: usage?.dbbyte.remainingBytes || 0,
      subline: `A: ${(usage?.dbbyte.classARequests || 0).toLocaleString()} / ${(usage?.dbbyte.classALimit || 0).toLocaleString()} · B: ${(usage?.dbbyte.classBRequests || 0).toLocaleString()}`,
      statusLabel: primaryProvider === 'dbbyte' ? 'Primary' : 'Ready',
    },
    {
      key: 'filebase',
      title: 'Filebase',
      icon: <Layers size={16} />,
      configured: Boolean(usage?.filebase.configured),
      activeBytes: usage?.filebase.activeBytes || 0,
      budgetBytes: usage?.filebase.budgetBytes || 0,
      remainingBytes: usage?.filebase.remainingBytes || 0,
      subline: `${usage?.filebase.cachedObjects || 0} cached · ${usage?.filebase.activeJobs || 0} active job`,
      statusLabel: primaryProvider === 'filebase' ? 'Primary' : 'LRU Cache',
    },
    {
      key: 'b2_emergency',
      title: 'Backblaze B2',
      icon: <HardDrive size={16} />,
      configured: Boolean(usage?.b2?.configured),
      activeBytes: usage?.b2?.activeBytes || 0,
      budgetBytes: usage?.b2?.budgetBytes || 0,
      remainingBytes: usage?.b2?.remainingBytes || 0,
      subline: `${usage?.b2?.headTailCount || 0} fast-start · ${usage?.b2?.fullObjectCount || 0} full video`,
      statusLabel: usage?.b2EmergencyFallback.enabled ? 'Emergency On' : 'Video Cache',
    },
  ];

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      {/* Slim Header Bar */}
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
            <h1 style={{ margin: 0, fontSize: 'var(--text-xl)', fontWeight: 700 }}>Cloud Services</h1>
            <StatusPill tone={livePolling ? 'ok' : 'warn'} dot>
              {livePolling ? 'Live' : 'Paused'}
            </StatusPill>
          </div>
          <div style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)', marginTop: 2 }}>
            Zero-knowledge multi-cloud routing &amp; Drive pool
            {lastUpdated ? ` · Synced ${lastUpdated.toLocaleTimeString()}` : ''}
          </div>
        </div>

        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
          <Button variant="secondary" size="sm" onClick={() => setLivePolling((p) => !p)}>
            {livePolling ? <Pause size={13} /> : <Play size={13} />}
            <span>{livePolling ? 'Pause' : 'Live'}</span>
          </Button>
          <Button variant="secondary" size="sm" onClick={() => loadCloudState(false)} disabled={loading}>
            <RefreshCw size={13} />
            <span>Refresh</span>
          </Button>
          <Button variant="secondary" size="sm" onClick={() => handleCleanup(false)} disabled={cleaning}>
            <Trash2 size={13} />
            <span>{cleaning ? 'Cleaning...' : 'Cleanup'}</span>
          </Button>
          <Button variant="secondary" size="sm" onClick={() => handleCleanup(true)} disabled={cleaning}>
            <span>Clear Failed</span>
          </Button>
        </div>
      </div>

      {/* Warnings (only when non-empty) */}
      {usage?.warnings && usage.warnings.length > 0 && (
        <Card variant="compact">
          <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
            {usage.warnings.map((w, idx) => (
              <div
                key={idx}
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  gap: 8,
                  color: 'var(--warn)',
                  fontSize: 'var(--text-xs)',
                  fontWeight: 500,
                }}
              >
                <AlertTriangle size={14} />
                <span>{w}</span>
              </div>
            ))}
          </div>
        </Card>
      )}

      {/* Clean 3-Stat Overview Strip */}
      <div
        style={{
          display: 'grid',
          gridTemplateColumns: 'repeat(auto-fit, minmax(240px, 1fr))',
          gap: 12,
        }}
      >
        <Card variant="compact">
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 6 }}>
            <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Online Upload Path</span>
            <Chip
              active={usage?.routing?.zeroRenderOnlineUploads !== false}
              disabled={switchingPrimary || Boolean(usage?.routing?.renderRelayDisabled)}
              onClick={handleToggleZeroRenderUploads}
            >
              {usage?.routing?.renderRelayDisabled
                ? 'Zero-Render Only'
                : usage?.routing?.zeroRenderOnlineUploads !== false
                  ? 'Zero-Render Cloud'
                  : 'Render Relay'}
            </Chip>
          </div>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontWeight: 600 }}>
            {onlineDevices.length > 0 ? <Wifi size={16} color="var(--ok)" /> : <WifiOff size={16} color="var(--warn)" />}
            <span>
              {onlineDevices.length > 0
                ? usage?.routing?.zeroRenderOnlineUploads !== false
                  ? `${onlineDevices.length} Online · Direct Cloud -> Phone`
                  : `${onlineDevices.length} Online · WS Relay`
                : 'Offline · Cloud Staging Active'}
            </span>
          </div>
          <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginTop: 6 }}>
            {usage?.routing?.totalIndexedFiles ?? 0} indexed files · {activeJobs.length} active job(s)
          </div>
        </Card>

        <Card variant="compact">
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 6 }}>
            <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Primary Target</span>
            <span style={{ fontSize: 'var(--text-xs)', fontWeight: 600, color: 'var(--accent)' }}>
              Next: {nextProviderLabel}
            </span>
          </div>
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
            {(
              [
                ['gdrive', 'GDrive', Boolean(usage?.gdrive?.activeAccountCount)],
                ['tigris', 'Tigris', Boolean(usage?.tigris.configured)],
                ['dbbyte', 'DBByte', Boolean(usage?.dbbyte.configured)],
                ['filebase', 'Filebase', Boolean(usage?.filebase.configured)],
              ] as const
            ).map(([key, label, enabled]) => (
              <Chip
                key={key}
                active={primaryProvider === key}
                disabled={switchingPrimary || !enabled}
                onClick={() => handleSwitchPrimary(key)}
              >
                {label}
              </Chip>
            ))}
          </div>
        </Card>

        <Card variant="compact">
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'baseline', marginBottom: 6 }}>
            <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Combined Cloud Capacity</span>
            <span style={{ fontSize: 'var(--text-xs)', fontWeight: 600 }}>
              {formatBytes(totalCloudRemaining)} free
            </span>
          </div>
          <ProgressBar percent={pct(totalCloudUsed, totalCloudBudget || 1)} />
          <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginTop: 6 }}>
            {formatBytes(totalCloudUsed)} used of {formatBytes(totalCloudBudget)}
          </div>
        </Card>
      </div>

      {/* Primary Section Navigation */}
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 10 }}>
        <SegmentedControl<PageTab>
          ariaLabel="Cloud services sections"
          value={activeTab}
          onChange={setActiveTab}
          options={[
            { value: 'clouds', label: 'Storage Clouds' },
            { value: 'gdrive', label: `Google Drive (${usage?.gdrive?.accountCount || 0})` },
            { value: 'activity', label: `Jobs & Cache (${jobs.length + fbItems.length})` },
          ]}
        />
        {activeTab === 'gdrive' && (
          <Button
            variant="primary"
            size="sm"
            onClick={() => {
              setDriveConnectTab('oauth');
              setDriveConnectOpen(true);
            }}
          >
            <Plus size={14} />
            <span>Connect Google Drive</span>
          </Button>
        )}
      </div>

      {/* TAB 1: STORAGE CLOUDS */}
      {activeTab === 'clouds' && (
        <div
          style={{
            display: 'grid',
            gridTemplateColumns: 'repeat(auto-fit, minmax(300px, 1fr))',
            gap: 12,
          }}
        >
          {/* Google Drive Pool Summary Card */}
          <Card>
            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 10 }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontWeight: 700 }}>
                <ShieldCheck size={17} />
                <span>Google Drive Pool</span>
              </div>
              <StatusPill tone={(usage?.gdrive?.activeAccountCount || 0) > 0 ? 'ok' : 'warn'}>
                {(usage?.gdrive?.activeAccountCount || 0) > 0
                  ? primaryProvider === 'gdrive'
                    ? 'Primary'
                    : `${usage?.gdrive?.activeAccountCount} Active`
                  : 'Not Linked'}
              </StatusPill>
            </div>

            <div style={{ fontSize: 'var(--text-sm)', marginBottom: 6 }}>
              <strong>{formatBytes(usage?.gdrive?.totalFreeBytes || 0)}</strong> free of{' '}
              {formatBytes(gdriveLimit)}
            </div>
            <ProgressBar percent={pct(gdriveUsed, gdriveLimit || 1)} />
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginTop: 6 }}>
              Pinned: {formatBytes(usage?.gdrive?.totalPinnedBytes || 0)} · Auto-LRU:{' '}
              {formatBytes(usage?.gdrive?.totalLruBytes || 0)}
            </div>

            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginTop: 12, paddingTop: 10, borderTop: '1px solid var(--border)' }}>
              <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                {usage?.gdrive?.accountCount || 0} account(s) · Zero card
              </span>
              <div style={{ display: 'flex', gap: 6 }}>
                <Button
                  variant="primary"
                  size="sm"
                  onClick={() => {
                    setDriveConnectTab('oauth');
                    setDriveConnectOpen(true);
                  }}
                >
                  <Plus size={12} />
                  <span>Add Drive</span>
                </Button>
                <Button variant="secondary" size="sm" onClick={() => setActiveTab('gdrive')}>
                  <span>Manage</span>
                </Button>
              </div>
            </div>
          </Card>

          {/* S3 Provider Cards */}
          {s3Cards.map((card) => {
            const ctrl = usage?.providerControls?.[card.key];
            const ratio = pct(card.activeBytes, card.budgetBytes || 1);
            const isPaused = ctrl?.disconnected || ctrl?.enabled === false || ctrl?.mode === 'disabled';
            return (
              <Card key={card.key}>
                <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 10 }}>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontWeight: 700 }}>
                    {card.icon}
                    <span>{card.title}</span>
                  </div>
                  <StatusPill
                    tone={
                      !card.configured || isPaused
                        ? 'danger'
                        : primaryProvider === card.key
                          ? 'accent'
                          : usageTone(ratio)
                    }
                  >
                    {!card.configured ? (isPaused ? 'Paused' : 'Off') : card.statusLabel}
                  </StatusPill>
                </div>

                <div style={{ fontSize: 'var(--text-sm)', marginBottom: 6 }}>
                  <strong>{formatBytes(card.remainingBytes)}</strong> left of {formatBytes(card.budgetBytes)}
                </div>
                <ProgressBar percent={ratio} />
                <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginTop: 6 }}>
                  Used {formatBytes(card.activeBytes)} · {card.subline}
                </div>

                <div
                  style={{
                    display: 'flex',
                    justifyContent: 'space-between',
                    alignItems: 'center',
                    marginTop: 12,
                    paddingTop: 10,
                    borderTop: '1px solid var(--border)',
                    gap: 8,
                  }}
                >
                  <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                    {MODE_SHORT[ctrl?.mode || 'staging'] || 'Staging'} · #{ctrl?.priority ?? '-'}
                  </span>
                  <div style={{ display: 'flex', gap: 6 }}>
                    {ctrl && (
                      <Button
                        variant="secondary"
                        size="sm"
                        onClick={() =>
                          handleUpdateS3Control(
                            card.key,
                            { enabled: !ctrl.enabled },
                            ctrl.enabled ? `Paused ${card.title}` : `Resumed ${card.title}`
                          )
                        }
                      >
                        {ctrl.enabled ? <Pause size={12} /> : <Play size={12} />}
                        <span>{ctrl.enabled ? 'Pause' : 'Resume'}</span>
                      </Button>
                    )}
                    <Button variant="secondary" size="sm" onClick={() => openS3Manage(card.key)}>
                      <Sliders size={12} />
                      <span>Manage</span>
                    </Button>
                  </div>
                </div>
              </Card>
            );
          })}
        </div>
      )}

      {/* TAB 2: GOOGLE DRIVE POOL */}
      {activeTab === 'gdrive' && (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          {(usage?.gdrive?.accountCount || 0) > 0 && (
            <Card variant="compact">
              <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 'var(--text-xs)', marginBottom: 6 }}>
                <span>
                  Pinned Important: <strong>{formatBytes(usage?.gdrive?.totalPinnedBytes || 0)}</strong> · Auto-LRU:{' '}
                  <strong>{formatBytes(usage?.gdrive?.totalLruBytes || 0)}</strong>
                </span>
                <span>
                  <strong>{formatBytes(usage?.gdrive?.totalFreeBytes || 0)}</strong> free of{' '}
                  {formatBytes(gdriveLimit)}
                </span>
              </div>
              <ProgressBar percent={pct(gdriveUsed, gdriveLimit || 1)} />
            </Card>
          )}

          {(usage?.gdrive?.accounts?.length || 0) === 0 ? (
            <Card>
              <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'flex-start', gap: 10 }}>
                <div style={{ fontWeight: 600 }}>No Google Drive accounts linked yet</div>
                <div style={{ fontSize: 'var(--text-sm)', color: 'var(--muted)' }}>
                  Connect 1 or more free 15 GB Google accounts to store Important pins (never LRU-evicted), fast thumbnails, and zero-Render direct transfers.
                </div>
                <Button
                  variant="primary"
                  size="sm"
                  onClick={() => {
                    setDriveConnectTab('oauth');
                    setDriveConnectOpen(true);
                  }}
                >
                  <Plus size={14} />
                  <span>Connect Google Drive</span>
                </Button>
              </div>
            </Card>
          ) : (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              {usage?.gdrive?.accounts.map((acc) => {
                const usedAcc = acc.pinnedBytes + acc.lruBytes;
                return (
                  <Card key={acc.id} variant="compact">
                    <div
                      style={{
                        display: 'flex',
                        flexWrap: 'wrap',
                        alignItems: 'center',
                        justifyContent: 'space-between',
                        gap: 10,
                      }}
                    >
                      <div style={{ flex: '1 1 240px', minWidth: 0 }}>
                        <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontWeight: 600 }}>
                          <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                            {acc.label || acc.email}
                          </span>
                          <StatusPill tone={acc.enabled && acc.status === 'connected' ? 'ok' : 'warn'}>
                            {!acc.enabled ? 'Paused' : acc.status}
                          </StatusPill>
                          <StatusPill tone="muted">
                            {MODE_SHORT[acc.mode] || acc.mode}
                          </StatusPill>
                        </div>
                        <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginTop: 3 }}>
                          {acc.email} · {formatBytes(acc.freeUsableBytes)} free / {formatBytes(acc.limitBytes)} · Pinned{' '}
                          {acc.pinnedCount} ({formatBytes(acc.pinnedBytes)}) · LRU {acc.lruCount} ({formatBytes(acc.lruBytes)})
                        </div>
                        <div style={{ marginTop: 6, maxWidth: 420 }}>
                          <ProgressBar percent={pct(usedAcc, acc.limitBytes || 1)} />
                        </div>
                      </div>

                      <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
                        <Button
                          variant="secondary"
                          size="sm"
                          onClick={() => handleUpdateDriveAccount(acc.id, { enabled: !acc.enabled })}
                        >
                          {acc.enabled ? <Pause size={12} /> : <Play size={12} />}
                          <span>{acc.enabled ? 'Pause' : 'Resume'}</span>
                        </Button>
                        <Button variant="secondary" size="sm" onClick={() => setManagingDriveId(acc.id)}>
                          <Sliders size={12} />
                          <span>Manage</span>
                        </Button>
                      </div>
                    </div>
                  </Card>
                );
              })}
            </div>
          )}
        </div>
      )}

      {/* TAB 3: JOBS & FILEBASE CACHE */}
      {activeTab === 'activity' && (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
          <Card title={`Two-Way Data Flow Logs (${flowLogs.length})`}>
            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 10, gap: 8, flexWrap: 'wrap' }}>
              <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                Tracks both inbound cloud pushes/deliveries and outbound agent/cloud retrievals with exact account &amp; role.
              </span>
              <div style={{ display: 'flex', gap: 6 }}>
                <Button variant="secondary" size="sm" onClick={() => loadCloudState(true)}>
                  <RefreshCw size={12} />
                  <span>Refresh</span>
                </Button>
                <Button
                  variant="danger"
                  size="sm"
                  disabled={clearingFlowLogs || flowLogs.length === 0}
                  onClick={handleClearFlowLogs}
                >
                  <Trash2 size={12} />
                  <span>{clearingFlowLogs ? 'Clearing...' : 'Clear Logs'}</span>
                </Button>
              </div>
            </div>
            {flowLogs.length === 0 ? (
              <div style={{ color: 'var(--muted)', fontSize: 'var(--text-sm)' }}>
                No two-way flow events recorded yet. Open a photo/video or upload to see live routing telemetry.
              </div>
            ) : (
              <div style={{ overflowX: 'auto' }}>
                <table style={{ width: '100%', borderCollapse: 'collapse', fontSize: 'var(--text-sm)' }}>
                  <thead>
                    <tr style={{ textAlign: 'left', color: 'var(--muted)', borderBottom: '1px solid var(--border)' }}>
                      <th style={{ padding: '6px 8px' }}>Flow</th>
                      <th style={{ padding: '6px 8px' }}>Cloud Service &amp; Account</th>
                      <th style={{ padding: '6px 8px' }}>Role</th>
                      <th style={{ padding: '6px 8px' }}>Size</th>
                      <th style={{ padding: '6px 8px' }}>Status</th>
                      <th style={{ padding: '6px 8px' }}>Time</th>
                    </tr>
                  </thead>
                  <tbody>
                    {flowLogs.map((log) => (
                      <tr key={log.id} style={{ borderBottom: '1px solid var(--border)' }}>
                        <td style={{ padding: '8px', fontWeight: 600 }}>{flowDirectionLabel(log.direction)}</td>
                        <td style={{ padding: '8px' }}>
                          <div>{PROVIDER_LABELS[log.provider] || log.provider}</div>
                          {log.account_label && (
                            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>{log.account_label}</div>
                          )}
                        </td>
                        <td style={{ padding: '8px' }}>
                          <StatusPill tone="muted">{MODE_SHORT[log.role] || log.role || log.stage}</StatusPill>
                        </td>
                        <td style={{ padding: '8px' }}>{log.size_bytes > 0 ? formatBytes(log.size_bytes) : '—'}</td>
                        <td style={{ padding: '8px' }}>
                          <StatusPill tone={log.status === 'ok' ? 'ok' : 'danger'}>{log.status}</StatusPill>
                          {log.detail && (
                            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginTop: 2 }}>
                              {log.detail}
                              {log.file_id ? ` · #${log.file_id.slice(-8)}` : ''}
                              {log.duration_ms > 0 ? ` · ${log.duration_ms >= 1000 ? `${(log.duration_ms / 1000).toFixed(1)}s` : `${log.duration_ms}ms`}` : ''}
                            </div>
                          )}
                        </td>
                        <td style={{ padding: '8px', color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>
                          {log.created_at ? formatTime(log.created_at) : '—'}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </Card>

          <Card title={`Staging & Routing Jobs (${jobs.length})`}>
            {jobs.length === 0 ? (
              <div style={{ display: 'flex', alignItems: 'center', gap: 8, color: 'var(--muted)', fontSize: 'var(--text-sm)' }}>
                <CheckCircle2 size={15} />
                <span>No staging jobs recorded.</span>
              </div>
            ) : (
              <div style={{ overflowX: 'auto' }}>
                <table style={{ width: '100%', borderCollapse: 'collapse', fontSize: 'var(--text-sm)' }}>
                  <thead>
                    <tr style={{ textAlign: 'left', color: 'var(--muted)', borderBottom: '1px solid var(--border)' }}>
                      <th style={{ padding: '6px 8px' }}>Cloud</th>
                      <th style={{ padding: '6px 8px' }}>Status</th>
                      <th style={{ padding: '6px 8px' }}>Size</th>
                      <th style={{ padding: '6px 8px' }}>Destination</th>
                      <th style={{ padding: '6px 8px' }}>Updated</th>
                    </tr>
                  </thead>
                  <tbody>
                    {jobs.slice(0, 25).map((job) => (
                      <tr key={job.id} style={{ borderBottom: '1px solid var(--border)' }}>
                        <td style={{ padding: '8px', fontWeight: 600 }}>
                          {job.provider ? PROVIDER_LABELS[job.provider] || job.provider : 'Direct'}
                        </td>
                        <td style={{ padding: '8px' }}>
                          <StatusPill tone={jobTone(job.status)}>{job.status}</StatusPill>
                          {job.last_error && (
                            <div style={{ color: 'var(--danger)', fontSize: 'var(--text-xs)', marginTop: 2 }}>
                              {job.last_error}
                            </div>
                          )}
                        </td>
                        <td style={{ padding: '8px' }}>{formatBytes(job.encrypted_size || 0)}</td>
                        <td style={{ padding: '8px', fontFamily: 'monospace', fontSize: 'var(--text-xs)' }}>
                          {job.dest_device_id}
                        </td>
                        <td style={{ padding: '8px', color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>
                          {job.updated_at ? formatTime(job.updated_at) : job.created_at ? formatTime(job.created_at) : '—'}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </Card>

          <Card title={`Filebase Pinned & LRU Cache (${fbItems.length})`}>
            {fbItems.some((i) => !i.objectKey) && (
              <div style={{ display: 'flex', justifyContent: 'flex-end', marginBottom: 10 }}>
                <Button
                  variant="secondary"
                  size="sm"
                  disabled={syncingPinId !== null}
                  onClick={handleSyncAllPending}
                >
                  <RefreshCw size={13} />
                  <span>{syncingPinId === 'ALL' ? 'Syncing...' : 'Sync All Pending'}</span>
                </Button>
              </div>
            )}
            {fbItems.length === 0 ? (
              <div style={{ color: 'var(--muted)', fontSize: 'var(--text-sm)' }}>
                No files cached in Filebase yet.
              </div>
            ) : (
              <div style={{ overflowX: 'auto' }}>
                <table style={{ width: '100%', borderCollapse: 'collapse', fontSize: 'var(--text-sm)' }}>
                  <thead>
                    <tr style={{ textAlign: 'left', color: 'var(--muted)', borderBottom: '1px solid var(--border)' }}>
                      <th style={{ padding: '6px 8px' }}>File</th>
                      <th style={{ padding: '6px 8px' }}>State</th>
                      <th style={{ padding: '6px 8px' }}>Size</th>
                      <th style={{ padding: '6px 8px' }}>Actions</th>
                    </tr>
                  </thead>
                  <tbody>
                    {fbItems.map((item) => (
                      <tr key={item.id} style={{ borderBottom: '1px solid var(--border)' }}>
                        <td style={{ padding: '8px', fontWeight: 600 }}>{item.name}</td>
                        <td style={{ padding: '8px' }}>
                          <StatusPill tone={item.objectKey ? 'ok' : 'warn'}>
                            {item.objectKey ? 'Cached' : 'Pending'}
                          </StatusPill>
                        </td>
                        <td style={{ padding: '8px' }}>{formatBytes(item.size || 0)}</td>
                        <td style={{ padding: '8px' }}>
                          <div style={{ display: 'flex', gap: 6 }}>
                            {!item.objectKey ? (
                              <Button
                                variant="secondary"
                                size="sm"
                                disabled={syncingPinId !== null}
                                onClick={() => handleSyncPendingItem(item)}
                              >
                                <RefreshCw size={12} />
                                <span>{syncingPinId === item.id ? '...' : 'Sync'}</span>
                              </Button>
                            ) : (
                              <Button variant="secondary" size="sm" onClick={() => handleFilebaseDownload(item)}>
                                <Download size={12} />
                                <span>Fetch</span>
                              </Button>
                            )}
                            <Button variant="secondary" size="sm" onClick={() => handleFilebaseEvict(item)}>
                              <Trash2 size={12} />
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
      )}

      {/* MODAL: Manage S3 Provider */}
      <BottomSheet
        open={managingS3 !== null}
        onClose={() => setManagingS3(null)}
        title={managingS3 ? `Manage ${PROVIDER_LABELS[managingS3] || managingS3}` : 'Manage Provider'}
      >
        {managingS3 && (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
            <div>
              <label style={{ display: 'block', fontSize: 'var(--text-xs)', color: 'var(--muted)', marginBottom: 4 }}>
                Behavior Role
              </label>
              <select
                className="c-input"
                value={managingS3Ctrl?.disconnected ? 'disabled' : (managingS3Ctrl?.mode || 'staging')}
                onChange={(e) => handleUpdateS3Control(managingS3, { mode: e.target.value })}
              >
                <option value="staging">{MODE_LABELS.staging}</option>
                <option value="lru_cache">{MODE_LABELS.lru_cache}</option>
                <option value="important_only">{MODE_LABELS.important_only}</option>
                <option value="video_cache">{MODE_LABELS.video_cache}</option>
                <option value="agent_retrieve">{MODE_LABELS.agent_retrieve}</option>
                <option value="emergency">{MODE_LABELS.emergency}</option>
                <option value="disabled">{MODE_LABELS.disabled}</option>
              </select>
            </div>

            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
              {managingS3Ctrl?.configured && (
                <Button variant="secondary" size="sm" onClick={() => handleTestS3(managingS3)}>
                  <CheckCircle2 size={13} />
                  <span>Test Connection</span>
                </Button>
              )}
              <Button variant="secondary" size="sm" onClick={() => setShowS3CredInputs((v) => !v)}>
                <KeyRound size={13} />
                <span>{showS3CredInputs ? 'Hide Credentials' : 'Edit Credentials'}</span>
              </Button>
              {!managingS3Ctrl?.enabled && managingS3Ctrl?.systemConfigured && (
                <Button variant="secondary" size="sm" onClick={(e) => handleSaveS3Credentials(e, managingS3, true)}>
                  <Play size={13} />
                  <span>Use Server Env</span>
                </Button>
              )}
              {managingS3Ctrl?.configured && (
                <Button variant="danger" size="sm" onClick={() => handlePurgeS3(managingS3)}>
                  <Trash2 size={13} />
                  <span>Delete All Data</span>
                </Button>
              )}
              {managingS3Ctrl?.enabled && (
                <Button variant="danger" size="sm" onClick={() => handleDisconnectS3(managingS3)}>
                  <Unplug size={13} />
                  <span>Disconnect</span>
                </Button>
              )}
            </div>

            {showS3CredInputs && (
              <form
                onSubmit={(e) => handleSaveS3Credentials(e, managingS3, false)}
                style={{
                  display: 'flex',
                  flexDirection: 'column',
                  gap: 8,
                  padding: 12,
                  borderRadius: 10,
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
                <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 8 }}>
                  <input
                    className="c-input"
                    placeholder="Region (e.g. auto)"
                    value={s3CredForm.region}
                    onChange={(e) => setS3CredForm((f) => ({ ...f, region: e.target.value }))}
                  />
                  <input
                    className="c-input"
                    placeholder="Bucket Name"
                    value={s3CredForm.bucket}
                    onChange={(e) => setS3CredForm((f) => ({ ...f, bucket: e.target.value }))}
                    required
                  />
                </div>
                <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 8 }}>
                  <input
                    className="c-input"
                    placeholder={managingS3 === 'b2_emergency' ? 'B2 Key ID' : 'Access Key ID'}
                    value={s3CredForm.accessKeyId}
                    onChange={(e) => setS3CredForm((f) => ({ ...f, accessKeyId: e.target.value }))}
                    required
                  />
                  <input
                    className="c-input"
                    type="password"
                    placeholder={managingS3 === 'b2_emergency' ? 'B2 Application Key' : 'Secret Access Key'}
                    value={s3CredForm.secretAccessKey}
                    onChange={(e) => setS3CredForm((f) => ({ ...f, secretAccessKey: e.target.value }))}
                    required
                  />
                </div>
                <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 8 }}>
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
                <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
                  <Button type="submit" variant="primary" size="sm">
                    Save &amp; Connect
                  </Button>
                </div>
              </form>
            )}
          </div>
        )}
      </BottomSheet>

      {/* MODAL: Manage Google Drive Account */}
      <BottomSheet
        open={managingDriveAcc !== null}
        onClose={() => setManagingDriveId(null)}
        title={managingDriveAcc ? managingDriveAcc.label || managingDriveAcc.email : 'Manage Drive Account'}
      >
        {managingDriveAcc && (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              {managingDriveAcc.email} · {formatBytes(managingDriveAcc.freeUsableBytes)} free of{' '}
              {formatBytes(managingDriveAcc.limitBytes)} (Reserved scratch: {formatBytes(managingDriveAcc.reservedScratchBytes)})
            </div>

            <div>
              <label style={{ display: 'block', fontSize: 'var(--text-xs)', color: 'var(--muted)', marginBottom: 4 }}>
                Account Role
              </label>
              <select
                className="c-input"
                value={managingDriveAcc.mode}
                onChange={(e) => handleUpdateDriveAccount(managingDriveAcc.id, { mode: e.target.value })}
              >
                <option value="drop">{MODE_LABELS.drop}</option>
                <option value="lru_cache">{MODE_LABELS.lru_cache}</option>
                <option value="staging">{MODE_LABELS.staging}</option>
                <option value="important_only">{MODE_LABELS.important_only}</option>
                <option value="video_cache">{MODE_LABELS.video_cache}</option>
                <option value="agent_retrieve">{MODE_LABELS.agent_retrieve}</option>
                <option value="emergency">{MODE_LABELS.emergency}</option>
                <option value="disabled">{MODE_LABELS.disabled}</option>
              </select>
            </div>

            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
              <Button
                variant="secondary"
                size="sm"
                onClick={() => handleUpdateDriveAccount(managingDriveAcc.id, { enabled: !managingDriveAcc.enabled })}
              >
                {managingDriveAcc.enabled ? <Pause size={13} /> : <Play size={13} />}
                <span>{managingDriveAcc.enabled ? 'Pause Account' : 'Resume Account'}</span>
              </Button>
              <Button variant="secondary" size="sm" onClick={() => handleRefreshDriveQuota(managingDriveAcc.id)}>
                <RefreshCw size={13} />
                <span>Refresh Quota</span>
              </Button>
              <Button variant="secondary" size="sm" onClick={() => handleEvictDriveLru(managingDriveAcc.id)}>
                <Trash2 size={13} />
                <span>Evict 512 MB LRU</span>
              </Button>
              <Button variant="danger" size="sm" onClick={() => handlePurgeDrive(managingDriveAcc.id, managingDriveAcc.email)}>
                <Trash2 size={13} />
                <span>Delete All Data</span>
              </Button>
              <Button variant="danger" size="sm" onClick={() => handleDisconnectDrive(managingDriveAcc.id)}>
                <Unplug size={13} />
                <span>Disconnect</span>
              </Button>
            </div>
          </div>
        )}
      </BottomSheet>

      {/* MODAL: Connect Google Drive */}
      <BottomSheet
        open={driveConnectOpen}
        onClose={() => setDriveConnectOpen(false)}
        title="Connect Google Drive"
      >
        <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
          <SegmentedControl<DriveConnectMode>
            ariaLabel="Google Drive connection method"
            value={driveConnectTab}
            onChange={setDriveConnectTab}
            options={[
              { value: 'oauth', label: 'Google Sign-In' },
              { value: 'setup', label: 'OAuth Setup' },
              { value: 'token', label: 'Refresh Token' },
            ]}
          />

          {driveConnectTab === 'oauth' && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
              <div style={{ fontSize: 'var(--text-sm)', color: 'var(--muted)' }}>
                Sign in directly with any Google account (15 GB free, no card). You will be asked to choose which account to add.
              </div>
              {redirectUri && (
                <div style={{ display: 'flex', alignItems: 'center', gap: 6, fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                  <code style={{ flex: 1, overflow: 'hidden', textOverflow: 'ellipsis' }}>{redirectUri}</code>
                  <Button
                    variant="secondary"
                    size="sm"
                    onClick={() => {
                      navigator.clipboard?.writeText(redirectUri);
                      showToast('Copied Redirect URI', 'ok');
                    }}
                  >
                    <Copy size={12} />
                    <span>Copy URI</span>
                  </Button>
                </div>
              )}
              <Button variant="primary" onClick={handleStartGoogleOAuth}>
                <Plus size={15} />
                <span>Continue with Google Sign-In</span>
              </Button>
            </div>
          )}

          {driveConnectTab === 'setup' && (
            <form onSubmit={handleSaveOAuthAndLogin} style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                Paste your Google Cloud Console Web OAuth Client ID &amp; Secret once (Enable Drive API &amp; add the Redirect URI below).
              </div>
              <div style={{ display: 'flex', gap: 6 }}>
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
                  Copy
                </Button>
              </div>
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
              <Button type="submit" variant="primary">
                Save &amp; Login with Google
              </Button>
            </form>
          )}

          {driveConnectTab === 'token' && (
            <form onSubmit={handleConnectDriveToken} style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 8 }}>
                <input
                  className="c-input"
                  placeholder="Email (optional)"
                  value={driveTokenForm.email}
                  onChange={(e) => setDriveTokenForm((f) => ({ ...f, email: e.target.value }))}
                />
                <input
                  className="c-input"
                  placeholder="Label (e.g. Work 15GB)"
                  value={driveTokenForm.label}
                  onChange={(e) => setDriveTokenForm((f) => ({ ...f, label: e.target.value }))}
                />
              </div>
              <select
                className="c-input"
                value={driveTokenForm.mode}
                onChange={(e) => setDriveTokenForm((f) => ({ ...f, mode: e.target.value }))}
              >
                <option value="drop">{MODE_LABELS.drop}</option>
                <option value="lru_cache">{MODE_LABELS.lru_cache}</option>
                <option value="staging">{MODE_LABELS.staging}</option>
                <option value="important_only">{MODE_LABELS.important_only}</option>
                <option value="video_cache">{MODE_LABELS.video_cache}</option>
                <option value="agent_retrieve">{MODE_LABELS.agent_retrieve}</option>
              </select>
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
                  placeholder="Custom Client ID (optional)"
                  value={driveTokenForm.clientId}
                  onChange={(e) => setDriveTokenForm((f) => ({ ...f, clientId: e.target.value }))}
                />
                <input
                  className="c-input"
                  type="password"
                  placeholder="Custom Client Secret (optional)"
                  value={driveTokenForm.clientSecret}
                  onChange={(e) => setDriveTokenForm((f) => ({ ...f, clientSecret: e.target.value }))}
                />
              </div>
              <Button type="submit" variant="primary">
                Save &amp; Connect Drive Account
              </Button>
            </form>
          )}
        </div>
      </BottomSheet>
    </div>
  );
};
