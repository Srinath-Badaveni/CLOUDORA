import React from 'react';
import { ArrowUpRight, ArrowDownLeft, FileText, HardDrive, RefreshCw, Smartphone, Wifi, WifiOff } from 'lucide-react';
import { formatBytes, formatTime } from '../api/client';
import { Button } from '../components/Button';
import { Card, StatusPill, StatusTone } from '../components/Card';
import { EmptyState } from '../components/EmptyState';
import { EntryTypeIcon } from '../components/FileCard';
import { ProgressBar, StorageRing } from '../components/StorageRing';
import { Device, FileEntry, StorageVolume, TransferRecord } from '../types';

interface Props {
  devices: Device[];
  recentFiles: (FileEntry & { deviceName?: string })[];
  transfers: TransferRecord[];
  onRefreshDevice: (deviceId: string) => void;
  onOpenVolume: (deviceId: string, volumeKey: 'internal' | 'microsd') => void;
  onGoDevices: () => void;
}

function volumeStatusTone(status: StorageVolume['status']): StatusTone {
  if (status === 'writable' || status === 'mounted') return 'ok';
  if (status === 'readable' || status === 'permission_required') return 'warn';
  return 'danger';
}

export const DashboardPage: React.FC<Props> = ({
  devices,
  recentFiles,
  transfers,
  onRefreshDevice,
  onOpenVolume,
  onGoDevices,
}) => {
  const primaryDevice = devices.find((d) => d.status !== 'revoked') || devices[0];

  if (!primaryDevice) {
    return (
      <Card>
        <EmptyState
          icon={<Smartphone size={26} strokeWidth={1.75} />}
          title="No Redmi Device Paired Yet"
          description="Pair your Redmi 9 Power running Cloudora Agent to inspect real internal and microSD storage and browse your files."
          action={
            <Button variant="primary" onClick={onGoDevices}>
              Pair Redmi Device
            </Button>
          }
        />
      </Card>
    );
  }

  const internalVol = primaryDevice.volumes.find((v) => v.volumeKey === 'internal');
  const microSdVol = primaryDevice.volumes.find((v) => v.volumeKey === 'microsd');

  // Total available storage computed strictly from real reported volumes
  const totalAvailableBytes = primaryDevice.volumes.reduce(
    (sum, v) => sum + (v.readable ? v.availableBytes : 0),
    0
  );
  const activeTransfers = transfers.filter((t) => t.status === 'transferring');

  const renderVolumeCard = (vol: StorageVolume | undefined, fallbackTitle: string, key: 'internal' | 'microsd') => {
    if (!vol) {
      return (
        <Card key={key}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 12 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
              <HardDrive size={18} strokeWidth={1.75} color="var(--accent)" />
              <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>{fallbackTitle}</h3>
            </div>
            <StatusPill tone="muted">Awaiting report</StatusPill>
          </div>
          <p style={{ color: 'var(--muted)', fontSize: 'var(--text-sm)', margin: 0 }}>
            Waiting for Redmi agent to report real {fallbackTitle} capacity.
          </p>
        </Card>
      );
    }

    const pct = vol.totalBytes > 0 ? Math.min(100, Math.round((vol.usedBytes / vol.totalBytes) * 100)) : 0;

    return (
      <Card key={key}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', gap: 16 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 16, minWidth: 0, flex: 1 }}>
            <StorageRing percent={pct} size={84} strokeWidth={8} label={`${vol.label} ${pct}% used`} />
            <div style={{ minWidth: 0, flex: 1 }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap', marginBottom: 4 }}>
                <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>{vol.label}</h3>
                <StatusPill tone={volumeStatusTone(vol.status)}>{vol.status.replace('_', ' ')}</StatusPill>
              </div>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                {vol.mountPath || 'Not mounted'} · {vol.adapterType}
              </div>
              <div
                className="tabular-nums"
                style={{ display: 'flex', flexWrap: 'wrap', gap: 12, marginTop: 10, fontSize: 'var(--text-xs)' }}
              >
                <span>
                  <strong style={{ color: 'var(--text)' }}>{formatBytes(vol.usedBytes)}</strong>{' '}
                  <span style={{ color: 'var(--muted)' }}>used</span>
                </span>
                <span>
                  <strong style={{ color: 'var(--ok)' }}>{formatBytes(vol.availableBytes)}</strong>{' '}
                  <span style={{ color: 'var(--muted)' }}>free</span>
                </span>
                <span>
                  <strong style={{ color: 'var(--text)' }}>{formatBytes(vol.totalBytes)}</strong>{' '}
                  <span style={{ color: 'var(--muted)' }}>total</span>
                </span>
              </div>
            </div>
          </div>
        </div>

        {vol.details && typeof vol.details.message === 'string' && !vol.writable && (
          <div
            style={{
              marginTop: 12,
              padding: '8px 12px',
              borderRadius: 'var(--radius-control)',
              background: 'var(--warn-soft)',
              color: 'var(--warn)',
              fontSize: 'var(--text-xs)',
            }}
          >
            {vol.details.message}
          </div>
        )}

        <div style={{ marginTop: 14, display: 'flex', justifyContent: 'flex-end' }}>
          <Button
            variant="secondary"
            size="sm"
            disabled={!vol.readable}
            onClick={() => onOpenVolume(primaryDevice.id, key)}
          >
            Browse {vol.label}
          </Button>
        </div>
      </Card>
    );
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 20 }}>
      {/* Device Health Card */}
      <Card>
        <div style={{ display: 'flex', flexWrap: 'wrap', justifyContent: 'space-between', alignItems: 'center', gap: 16 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 14, minWidth: 0 }}>
            <div
              style={{
                width: 48,
                height: 48,
                borderRadius: 14,
                background: 'var(--accent-soft)',
                color: 'var(--accent)',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
                flexShrink: 0,
              }}
            >
              <Smartphone size={22} strokeWidth={1.75} />
            </div>
            <div style={{ minWidth: 0 }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
                <h2 style={{ margin: 0, fontSize: 'var(--text-lg)', fontWeight: 600 }}>{primaryDevice.deviceName}</h2>
                {primaryDevice.status === 'online' ? (
                  <StatusPill tone="ok" dot>
                    <Wifi size={12} strokeWidth={1.75} />
                    Online
                  </StatusPill>
                ) : (
                  <StatusPill tone="danger" dot>
                    <WifiOff size={12} strokeWidth={1.75} />
                    {primaryDevice.status}
                  </StatusPill>
                )}
              </div>
              <div style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)', marginTop: 4 }}>
                ID <code>{primaryDevice.id}</code> · Agent v{primaryDevice.agentVersion || '—'} · Last sync {formatTime(primaryDevice.lastSyncAt || primaryDevice.lastSeenAt)}
              </div>
            </div>
          </div>

          <div style={{ display: 'flex', alignItems: 'center', gap: 16 }}>
            <div style={{ textAlign: 'right' }}>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Total Available</div>
              <div className="tabular-nums" style={{ fontSize: 'var(--text-lg)', fontWeight: 600 }}>
                {formatBytes(totalAvailableBytes)}
              </div>
            </div>
            <Button
              variant="secondary"
              disabled={primaryDevice.status !== 'online'}
              onClick={() => onRefreshDevice(primaryDevice.id)}
            >
              <RefreshCw size={15} strokeWidth={1.75} />
              Refresh
            </Button>
          </div>
        </div>
      </Card>

      {/* Storage Rings */}
      <div className="c-grid-2">
        {renderVolumeCard(internalVol, 'Internal Storage', 'internal')}
        {renderVolumeCard(microSdVol, 'Portable microSD', 'microsd')}
      </div>

      {/* Recent Files Strip */}
      <Card className="c-section-defer">
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 12 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <FileText size={18} strokeWidth={1.75} color="var(--accent)" />
            <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>Recent Files</h3>
          </div>
          <Button variant="ghost" size="sm" onClick={() => onOpenVolume(primaryDevice.id, 'internal')}>
            Open My Files
          </Button>
        </div>

        {recentFiles.length === 0 ? (
          <p style={{ color: 'var(--muted)', fontSize: 'var(--text-sm)', margin: 0 }}>
            Browse a folder in My Files to populate your recent files strip.
          </p>
        ) : (
          <div className="c-scroll-row" style={{ paddingBottom: 4 }}>
            {recentFiles.slice(0, 10).map((f) => (
              <button
                key={`${f.volumeKey}:${f.relativePath}`}
                type="button"
                onClick={() => onOpenVolume(primaryDevice.id, f.volumeKey)}
                style={{
                  minWidth: 184,
                  maxWidth: 210,
                  padding: 12,
                  borderRadius: 'var(--radius-control)',
                  border: '1px solid var(--border)',
                  background: 'var(--surface-2)',
                  color: 'var(--text)',
                  display: 'flex',
                  alignItems: 'center',
                  gap: 10,
                  cursor: 'pointer',
                  textAlign: 'left',
                  flexShrink: 0,
                }}
              >
                <span
                  style={{
                    width: 34,
                    height: 34,
                    borderRadius: 10,
                    background: 'var(--surface)',
                    display: 'inline-flex',
                    alignItems: 'center',
                    justifyContent: 'center',
                    flexShrink: 0,
                  }}
                >
                  <EntryTypeIcon entry={f} size={18} />
                </span>
                <span style={{ minWidth: 0, flex: 1 }}>
                  <div
                    style={{
                      fontSize: 'var(--text-xs)',
                      fontWeight: 600,
                      overflow: 'hidden',
                      textOverflow: 'ellipsis',
                      whiteSpace: 'nowrap',
                    }}
                  >
                    {f.name}
                  </div>
                  <div className="tabular-nums" style={{ fontSize: 11, color: 'var(--muted)' }}>
                    {f.volumeKey === 'microsd' ? 'SD Card' : 'Internal'} · {formatBytes(f.size)}
                  </div>
                </span>
              </button>
            ))}
          </div>
        )}
      </Card>

      {/* Active Transfers */}
      <Card className="c-section-defer">
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 12 }}>
          <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>
            Active Transfers ({activeTransfers.length})
          </h3>
        </div>
        {activeTransfers.length === 0 ? (
          <p style={{ color: 'var(--muted)', fontSize: 'var(--text-sm)', margin: 0 }}>
            No active transfers right now.
          </p>
        ) : (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
            {activeTransfers.map((t) => {
              const pct = t.total_size > 0 ? Math.min(100, Math.round((t.bytes_transferred / t.total_size) * 100)) : 0;
              return (
                <div
                  key={t.id}
                  style={{
                    padding: 12,
                    borderRadius: 'var(--radius-control)',
                    background: 'var(--surface-2)',
                    border: '1px solid var(--border)',
                    display: 'flex',
                    flexDirection: 'column',
                    gap: 8,
                  }}
                >
                  <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 8, minWidth: 0, fontWeight: 500 }}>
                      {t.direction === 'upload' ? (
                        <ArrowUpRight size={15} strokeWidth={1.75} color="var(--accent)" />
                      ) : (
                        <ArrowDownLeft size={15} strokeWidth={1.75} color="var(--ok)" />
                      )}
                      <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{t.file_name}</span>
                    </span>
                    <span className="tabular-nums" style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                      {pct}% · {formatBytes(t.bytes_transferred)} / {formatBytes(t.total_size)}
                    </span>
                  </div>
                  <ProgressBar percent={pct} ariaLabel={`${t.file_name} progress`} />
                </div>
              );
            })}
          </div>
        )}
      </Card>
    </div>
  );
};
