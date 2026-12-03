import React from 'react';
import {
  ArrowDownLeft, ArrowUpRight, FileText, FolderOpen, HardDrive,
  Image as ImageIcon, RefreshCw, Smartphone, Upload, Video, Wifi, WifiOff,
} from 'lucide-react';
import { formatBytes, formatTime } from '../api/client';
import { Button } from '../components/Button';
import { Card, StatusPill, StatusTone } from '../components/Card';
import { EmptyState } from '../components/EmptyState';
import { EntryTypeIcon } from '../components/FileCard';
import { ProgressBar, StorageRing } from '../components/StorageRing';
import { Device, FileEntry, StorageVolume, TransferRecord } from '../types';

interface Props {
  userName?: string;
  devices: Device[];
  recentFiles: (FileEntry & { deviceName?: string })[];
  transfers: TransferRecord[];
  onRefreshDevice: (deviceId: string) => void;
  onOpenVolume: (deviceId: string, volumeKey: 'internal' | 'microsd') => void;
  onOpenCategory?: (category: 'photos' | 'videos' | 'documents') => void;
  onUploadShortcut?: () => void;
  onGoDevices: () => void;
}

function volumeStatusTone(status: StorageVolume['status']): StatusTone {
  if (status === 'writable' || status === 'mounted') return 'ok';
  if (status === 'readable' || status === 'permission_required') return 'warn';
  return 'danger';
}

export const DashboardPage: React.FC<Props> = ({
  userName = 'Cloudora User',
  devices,
  recentFiles,
  transfers,
  onRefreshDevice,
  onOpenVolume,
  onOpenCategory,
  onUploadShortcut,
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
  const totalUsedBytes = primaryDevice.volumes.reduce(
    (sum, v) => sum + (v.readable ? v.usedBytes : 0),
    0
  );
  const totalCapacityBytes = primaryDevice.volumes.reduce(
    (sum, v) => sum + (v.readable ? v.totalBytes : 0),
    0
  );
  const activeTransfers = transfers.filter((t) => t.status === 'transferring');
  const recentUploads = transfers.filter((t) => t.direction === 'upload' && t.status === 'completed').slice(0, 4);

  // Real breakdown from indexed recentFiles (never fabricated)
  const typeBreakdown = React.useMemo(() => {
    const counts = { image: 0, video: 0, pdf: 0, doc: 0, other: 0 };
    for (const f of recentFiles) {
      if (f.mimeCategory === 'image') counts.image++;
      else if (f.mimeCategory === 'video') counts.video++;
      else if (f.mimeCategory === 'pdf') counts.pdf++;
      else if (f.mimeCategory === 'document' || f.mimeCategory === 'text') counts.doc++;
      else counts.other++;
    }
    const total = Math.max(1, recentFiles.length);
    return [
      { key: 'image', label: 'Images', count: counts.image, pct: Math.round((counts.image / total) * 100), color: '#34D399' },
      { key: 'video', label: 'Videos', count: counts.video, pct: Math.round((counts.video / total) * 100), color: '#22D3EE' },
      { key: 'pdf', label: 'PDFs', count: counts.pdf, pct: Math.round((counts.pdf / total) * 100), color: '#FB7185' },
      { key: 'doc', label: 'Documents', count: counts.doc, pct: Math.round((counts.doc / total) * 100), color: '#FBBF24' },
      { key: 'other', label: 'Other', count: counts.other, pct: Math.round((counts.other / total) * 100), color: '#818CF8' },
    ];
  }, [recentFiles]);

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
      {/* Welcome & Hero Summary */}
      <Card elevated>
        <div style={{ display: 'flex', flexWrap: 'wrap', justifyContent: 'space-between', alignItems: 'center', gap: 18 }}>
          <div style={{ display: 'flex', flexDirection: 'column', gap: 6, minWidth: 0 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
              <h2 style={{ margin: 0, fontSize: 'var(--text-xl)', fontWeight: 700, letterSpacing: '-0.02em' }}>
                Welcome back, {userName}
              </h2>
              {primaryDevice.status === 'online' ? (
                <StatusPill tone="ok" dot>
                  <Wifi size={12} strokeWidth={1.75} />
                  {primaryDevice.deviceName} · Online
                </StatusPill>
              ) : (
                <StatusPill tone="danger" dot>
                  <WifiOff size={12} strokeWidth={1.75} />
                  {primaryDevice.deviceName} · {primaryDevice.status}
                </StatusPill>
              )}
            </div>
            <div style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>
              Agent v{primaryDevice.agentVersion || '—'} · Last sync {formatTime(primaryDevice.lastSyncAt || primaryDevice.lastSeenAt)}
            </div>
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 10, marginTop: 8 }}>
              <Button variant="primary" size="sm" disabled={primaryDevice.status !== 'online'} onClick={onUploadShortcut}>
                <Upload size={14} strokeWidth={1.75} />
                Upload Files
              </Button>
              <Button variant="secondary" size="sm" onClick={() => onOpenVolume(primaryDevice.id, 'internal')}>
                <FolderOpen size={14} strokeWidth={1.75} />
                Open My Files
              </Button>
              <Button
                variant="secondary"
                size="sm"
                disabled={primaryDevice.status !== 'online'}
                onClick={() => onRefreshDevice(primaryDevice.id)}
              >
                <RefreshCw size={14} strokeWidth={1.75} />
                Sync Storage
              </Button>
            </div>
          </div>

          <div style={{ display: 'flex', gap: 24, flexWrap: 'wrap' }}>
            <div>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', fontWeight: 500 }}>Total Used</div>
              <div className="tabular-nums" style={{ fontSize: 'var(--text-xl)', fontWeight: 800, color: 'var(--text)' }}>
                {formatBytes(totalUsedBytes)}
              </div>
              <div className="tabular-nums" style={{ fontSize: 11, color: 'var(--muted)' }}>
                of {formatBytes(totalCapacityBytes)}
              </div>
            </div>
            <div>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', fontWeight: 500 }}>Available Space</div>
              <div className="tabular-nums" style={{ fontSize: 'var(--text-xl)', fontWeight: 800, color: 'var(--ok)' }}>
                {formatBytes(totalAvailableBytes)}
              </div>
              <div style={{ fontSize: 11, color: 'var(--muted)' }}>
                Across {primaryDevice.volumes.filter((v) => v.readable).length} active volume(s)
              </div>
            </div>
          </div>
        </div>
      </Card>

      {/* Quick Access */}
      <div className="c-grid-4">
        <Card
          variant="compact"
          interactive
          style={{ cursor: 'pointer', display: 'flex', alignItems: 'center', gap: 12 }}
          onClick={() => onOpenVolume(primaryDevice.id, 'internal')}
        >
          <span style={{ width: 40, height: 40, borderRadius: 12, background: 'var(--accent-soft)', color: 'var(--accent)', display: 'inline-flex', alignItems: 'center', justifyContent: 'center' }}>
            <HardDrive size={19} />
          </span>
          <div>
            <div style={{ fontWeight: 600, fontSize: 'var(--text-sm)' }}>Internal Storage</div>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>{internalVol ? formatBytes(internalVol.availableBytes) + ' free' : 'Browse'}</div>
          </div>
        </Card>
        <Card
          variant="compact"
          interactive
          style={{ cursor: 'pointer', display: 'flex', alignItems: 'center', gap: 12 }}
          onClick={() => onOpenCategory?.('photos')}
        >
          <span style={{ width: 40, height: 40, borderRadius: 12, background: 'rgba(52, 211, 153, 0.16)', color: '#34D399', display: 'inline-flex', alignItems: 'center', justifyContent: 'center' }}>
            <ImageIcon size={19} />
          </span>
          <div>
            <div style={{ fontWeight: 600, fontSize: 'var(--text-sm)' }}>Photos</div>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>All folders</div>
          </div>
        </Card>
        <Card
          variant="compact"
          interactive
          style={{ cursor: 'pointer', display: 'flex', alignItems: 'center', gap: 12 }}
          onClick={() => onOpenCategory?.('videos')}
        >
          <span style={{ width: 40, height: 40, borderRadius: 12, background: 'var(--cyan-soft)', color: 'var(--cyan)', display: 'inline-flex', alignItems: 'center', justifyContent: 'center' }}>
            <Video size={19} />
          </span>
          <div>
            <div style={{ fontWeight: 600, fontSize: 'var(--text-sm)' }}>Videos</div>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>All folders</div>
          </div>
        </Card>
        <Card
          variant="compact"
          interactive
          style={{ cursor: 'pointer', display: 'flex', alignItems: 'center', gap: 12 }}
          onClick={() => onOpenCategory?.('documents')}
        >
          <span style={{ width: 40, height: 40, borderRadius: 12, background: 'rgba(251, 191, 36, 0.16)', color: '#FBBF24', display: 'inline-flex', alignItems: 'center', justifyContent: 'center' }}>
            <FileText size={19} />
          </span>
          <div>
            <div style={{ fontWeight: 600, fontSize: 'var(--text-sm)' }}>Docs &amp; PDFs</div>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>All folders</div>
          </div>
        </Card>
      </div>

      {/* Storage Rings */}
      <div className="c-grid-2">
        {renderVolumeCard(internalVol, 'Internal Storage', 'internal')}
        {renderVolumeCard(microSdVol, 'Portable microSD', 'microsd')}
      </div>

      {/* Indexed File Type Breakdown + Recent Uploads */}
      <div className="c-grid-2">
        <Card className="c-section-defer">
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 12 }}>
            <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 700 }}>Recent File Type Breakdown</h3>
            <span className="tabular-nums" style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              {recentFiles.length} indexed
            </span>
          </div>
          {recentFiles.length === 0 ? (
            <p style={{ color: 'var(--muted)', fontSize: 'var(--text-sm)', margin: 0 }}>
              Open My Files to index your folders and see file type distribution.
            </p>
          ) : (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              {typeBreakdown.map((item) => (
                <div key={item.key} style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
                  <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 'var(--text-xs)' }}>
                    <span style={{ fontWeight: 600, color: 'var(--text)' }}>{item.label}</span>
                    <span className="tabular-nums" style={{ color: 'var(--muted)' }}>
                      {item.count} ({item.pct}%)
                    </span>
                  </div>
                  <div className="c-progress" style={{ height: 6 }}>
                    <div className="c-progress__fill" style={{ width: `${item.pct}%`, background: item.color }} />
                  </div>
                </div>
              ))}
            </div>
          )}
        </Card>

        <Card className="c-section-defer">
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 12 }}>
            <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 700 }}>Recently Uploaded</h3>
            <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Completed</span>
          </div>
          {recentUploads.length === 0 ? (
            <p style={{ color: 'var(--muted)', fontSize: 'var(--text-sm)', margin: 0 }}>
              No completed uploads yet.
            </p>
          ) : (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              {recentUploads.map((u) => (
                <div
                  key={u.id}
                  style={{
                    display: 'flex',
                    justifyContent: 'space-between',
                    alignItems: 'center',
                    gap: 8,
                    padding: '8px 10px',
                    borderRadius: 10,
                    background: 'var(--surface-2)',
                    border: '1px solid var(--border-subtle)',
                  }}
                >
                  <span style={{ fontSize: 'var(--text-xs)', fontWeight: 600, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                    {u.file_name}
                  </span>
                  <span className="tabular-nums" style={{ fontSize: 11, color: 'var(--muted)', flexShrink: 0 }}>
                    {formatBytes(u.total_size)}
                  </span>
                </div>
              ))}
            </div>
          )}
        </Card>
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
