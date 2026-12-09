import React, { useEffect, useState } from 'react';
import {
  ArrowUpDown,
  Cloud,
  FolderOpen,
  HardDrive,
  LayoutDashboard,
  Settings,
  Share2,
  Smartphone,
  Sparkles,
  Wifi,
  WifiOff,
} from 'lucide-react';
import { apiFetch, formatBytes } from '../api/client';
import { Card, StatusPill } from '../components/Card';
import { Button } from '../components/Button';
import { Device, TransferRecord } from '../types';

export type LibrarySubRoute =
  | 'files'
  | 'cloud'
  | 'transfers'
  | 'shares'
  | 'devices'
  | 'settings'
  | 'highlights'
  | 'dashboard'
  | 'intelligence'
  | 'intelligence_settings';

interface CloudOverviewCompact {
  gdrive?: { activeAccountCount?: number; accountCount?: number; totalFreeBytes?: number; totalLimitBytes?: number; totalLruBytes?: number; totalPinnedBytes?: number };
  tigris?: { configured?: boolean; enabled?: boolean; mode?: string; activeBytes?: number; budgetBytes?: number; remainingBytes?: number };
  dbbyte?: { configured?: boolean; enabled?: boolean; mode?: string; activeBytes?: number; budgetBytes?: number; remainingBytes?: number };
  filebase?: { configured?: boolean; enabled?: boolean; mode?: string; activeBytes?: number; budgetBytes?: number; remainingBytes?: number };
  b2?: { configured?: boolean; activeBytes?: number; budgetBytes?: number; remainingBytes?: number };
  b2EmergencyFallback?: { configured?: boolean; enabled?: boolean; mode?: string; activeBytes?: number };
  routing?: { primaryProvider?: string; nextOfflineProvider?: string; totalIndexedFiles?: number };
}

interface LibraryPageProps {
  devices: Device[];
  transfers: TransferRecord[];
  online: boolean;
  onNavigate: (tab: LibrarySubRoute) => void;
  onUploadClick: () => void;
}

export const LibraryPage: React.FC<LibraryPageProps> = ({
  devices,
  transfers,
  online,
  onNavigate,
  onUploadClick,
}) => {
  const activeDevice = devices.find((d) => d.status === 'online') || devices[0];
  const pendingCount = transfers.filter((t) => t.status === 'pending' || t.status === 'in_progress').length;
  const failedCount = transfers.filter((t) => t.status === 'failed').length;
  const [cloud, setCloud] = useState<CloudOverviewCompact | null>(null);

  useEffect(() => {
    if (!online) return;
    apiFetch<CloudOverviewCompact>('/api/cloud/overview')
      .then((d) => setCloud(d))
      .catch(() => {});
  }, [online]);

  const sections: {
    tab: LibrarySubRoute;
    title: string;
    subtitle: string;
    icon: React.ReactNode;
    badge?: string;
  }[] = [
    {
      tab: 'intelligence',
      title: 'Personal Intelligence & Briefing',
      subtitle: 'Daily briefing, Storage Guardian health, detected trips & activity timeline',
      icon: <Sparkles size={18} strokeWidth={1.75} />,
    },
    {
      tab: 'files',
      title: 'My Files & Vault Folders',
      subtitle: 'Browse Internal & SD storage trees, upload files, manage folders',
      icon: <FolderOpen size={18} strokeWidth={1.75} />,
    },
    {
      tab: 'cloud',
      title: 'Cloud Services & Routing',
      subtitle: 'Configure Google Drive pool, Tigris, DBByte, Filebase LRU & B2',
      icon: <Cloud size={18} strokeWidth={1.75} />,
    },
    {
      tab: 'transfers',
      title: 'Upload Queue & Activity',
      subtitle: pendingCount > 0 ? `${pendingCount} active transfer(s)` : failedCount > 0 ? `${failedCount} failed upload(s)` : 'All transfers synced',
      icon: <ArrowUpDown size={18} strokeWidth={1.75} />,
      badge: failedCount > 0 ? `${failedCount} failed` : pendingCount > 0 ? `${pendingCount} active` : undefined,
    },
    {
      tab: 'highlights',
      title: 'Yearly Highlights',
      subtitle: 'Your annual recap across photos, videos, and active days',
      icon: <Sparkles size={18} strokeWidth={1.75} />,
    },
    {
      tab: 'shares',
      title: 'Shared Links',
      subtitle: 'Zero-knowledge encrypted share links, expirations, and revocations',
      icon: <Share2 size={18} strokeWidth={1.75} />,
    },
    {
      tab: 'devices',
      title: 'Devices & Agent Storage',
      subtitle: `${devices.length} linked device(s)`,
      icon: <Smartphone size={18} strokeWidth={1.75} />,
    },
    {
      tab: 'dashboard',
      title: 'Storage Overview',
      subtitle: 'Volume capacities and recent activity summary',
      icon: <LayoutDashboard size={18} strokeWidth={1.75} />,
    },
    {
      tab: 'settings',
      title: 'Settings & E2EE Keys',
      subtitle: 'Master password, recovery keys, device approval, theme',
      icon: <Settings size={18} strokeWidth={1.75} />,
    },
    {
      tab: 'intelligence_settings',
      title: 'Intelligence & Privacy Controls',
      subtitle: 'Daily briefing schedule, location opt-in, learned preferences & wipe',
      icon: <Sparkles size={18} strokeWidth={1.75} />,
    },
  ];

  const providerRows = cloud
    ? [
        {
          name: 'Google Drive Pool',
          connected: Boolean((cloud.gdrive?.activeAccountCount || 0) > 0),
          detail: `${cloud.gdrive?.activeAccountCount || 0}/${cloud.gdrive?.accountCount || 0} active · Free ${formatBytes(cloud.gdrive?.totalFreeBytes || 0)}`,
        },
        {
          name: 'Tigris',
          connected: Boolean(cloud.tigris?.configured && cloud.tigris?.enabled),
          detail: `${cloud.tigris?.mode || 'disabled'} · Used ${formatBytes(cloud.tigris?.activeBytes || 0)} / ${formatBytes(cloud.tigris?.budgetBytes || 0)}`,
        },
        {
          name: 'DBByte',
          connected: Boolean(cloud.dbbyte?.configured && cloud.dbbyte?.enabled),
          detail: `${cloud.dbbyte?.mode || 'disabled'} · Used ${formatBytes(cloud.dbbyte?.activeBytes || 0)} / ${formatBytes(cloud.dbbyte?.budgetBytes || 0)}`,
        },
        {
          name: 'Filebase',
          connected: Boolean(cloud.filebase?.configured && cloud.filebase?.enabled),
          detail: `${cloud.filebase?.mode || 'disabled'} · Used ${formatBytes(cloud.filebase?.activeBytes || 0)} / ${formatBytes(cloud.filebase?.budgetBytes || 0)}`,
        },
        {
          name: 'Backblaze B2',
          connected: Boolean(cloud.b2?.configured && cloud.b2EmergencyFallback?.enabled),
          detail: `${cloud.b2EmergencyFallback?.mode || 'emergency'} · Used ${formatBytes(cloud.b2?.activeBytes || 0)} / ${formatBytes(cloud.b2?.budgetBytes || 0)}`,
        },
      ]
    : [];

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      <Card variant="compact" style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', justifyContent: 'space-between', gap: 12 }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 12 }}>
          <div
            style={{
              width: 38,
              height: 38,
              borderRadius: 'var(--radius-control)',
              background: 'var(--surface-2)',
              border: '1px solid var(--border)',
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'center',
            }}
          >
            <HardDrive size={18} strokeWidth={1.75} />
          </div>
          <div>
            <div style={{ fontWeight: 600, fontSize: 'var(--text-sm)' }}>
              {activeDevice ? activeDevice.deviceName : 'Cloud-First Vault'}
            </div>
            <div style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>
              {online
                ? `Last sync: ${activeDevice?.lastSyncAt ? new Date(activeDevice.lastSyncAt).toLocaleString() : 'Live'} · Indexed: ${cloud?.routing?.totalIndexedFiles ?? '—'}`
                : 'Offline — viewing cached metadata'}
            </div>
          </div>
        </div>
        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
          {activeDevice && (
            <StatusPill tone={activeDevice.status === 'online' ? 'ok' : 'warn'} dot>
              {activeDevice.status === 'online' ? <Wifi size={12} /> : <WifiOff size={12} />}
              {activeDevice.status}
            </StatusPill>
          )}
          <Button variant="primary" size="sm" onClick={onUploadClick}>
            Upload Media
          </Button>
        </div>
      </Card>

      {/* Compact Cloud & Backup Status Panel across all providers */}
      {providerRows.length > 0 && (
        <Card variant="compact" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
            <div style={{ fontWeight: 700, fontSize: 'var(--text-sm)' }}>Storage & Backup Status</div>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              Queue: {pendingCount} · Failed: {failedCount} · Primary: {cloud?.routing?.primaryProvider || 'auto'}
            </div>
          </div>
          <div className="c-grid-2">
            {providerRows.map((p) => (
              <div
                key={p.name}
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  padding: '8px 10px',
                  borderRadius: 'var(--radius-control)',
                  background: 'var(--surface-2)',
                  border: '1px solid var(--border-subtle)',
                  gap: 8,
                }}
              >
                <div style={{ minWidth: 0 }}>
                  <div style={{ fontWeight: 600, fontSize: 'var(--text-xs)' }}>{p.name}</div>
                  <div style={{ fontSize: 11, color: 'var(--muted)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                    {p.detail}
                  </div>
                </div>
                <StatusPill tone={p.connected ? 'ok' : 'muted'} dot>
                  {p.connected ? 'Active' : 'Off'}
                </StatusPill>
              </div>
            ))}
          </div>
        </Card>
      )}

      <div className="c-grid-2">
        {sections.map((s) => (
          <Card
            key={s.tab}
            variant="compact"
            interactive
            onClick={() => onNavigate(s.tab)}
            style={{
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'space-between',
              gap: 12,
              cursor: 'pointer',
            }}
          >
            <div style={{ display: 'flex', alignItems: 'center', gap: 12, minWidth: 0 }}>
              <div
                style={{
                  width: 38,
                  height: 38,
                  borderRadius: 'var(--radius-control)',
                  background: 'var(--surface-2)',
                  border: '1px solid var(--border)',
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                  flexShrink: 0,
                }}
              >
                {s.icon}
              </div>
              <div style={{ minWidth: 0 }}>
                <div style={{ fontWeight: 600, fontSize: 'var(--text-sm)' }}>{s.title}</div>
                <div style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                  {s.subtitle}
                </div>
              </div>
            </div>
            {s.badge && (
              <StatusPill tone={failedCount > 0 && s.tab === 'transfers' ? 'danger' : 'accent'}>
                {s.badge}
              </StatusPill>
            )}
          </Card>
        ))}
      </div>
    </div>
  );
};
