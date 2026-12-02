  import React from 'react';
import { HardDrive, RefreshCw, Smartphone, Wifi, WifiOff, ArrowUpDown, FileText } from 'lucide-react';
import { formatBytes, formatTime } from '../api/client';
import { Device, FileEntry, StorageVolume, TransferRecord } from '../types';

interface Props {
  devices: Device[];
  recentFiles: (FileEntry & { deviceName?: string })[];
  transfers: TransferRecord[];
  onRefreshDevice: (deviceId: string) => void;
  onOpenVolume: (deviceId: string, volumeKey: 'internal' | 'microsd') => void;
  onGoDevices: () => void;
}

function VolumeBadge({ status }: { status: StorageVolume['status'] }) {
  if (status === 'writable' || status === 'mounted') {
    return <span className="badge badge-ok">{status}</span>;
  }
  if (status === 'readable' || status === 'permission_required') {
    return <span className="badge badge-warn">{status.replace('_', ' ')}</span>;
  }
  return <span className="badge badge-danger">{status}</span>;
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
      <div className="card" style={{ textAlign: 'center', padding: 40 }}>
        <Smartphone size={42} color="#3b82f6" />
        <h3>No Redmi Device Paired Yet</h3>
        <p style={{ color: 'var(--muted)', maxWidth: 460, margin: '8px auto 20px' }}>
          Pair your Redmi 9 Power running Termux to view real internal and microSD storage and browse your files.
        </p>
        <button className="btn-primary" onClick={onGoDevices}>
          Pair Redmi Device
        </button>
      </div>
    );
  }

  const internalVol = primaryDevice.volumes.find((v) => v.volumeKey === 'internal');
  const microSdVol = primaryDevice.volumes.find((v) => v.volumeKey === 'microsd');

  // Total available storage computed strictly from real reported volumes (never fabricated)
  const totalAvailableBytes = primaryDevice.volumes.reduce(
    (sum, v) => sum + (v.readable ? v.availableBytes : 0),
    0
  );
  const activeTransfers = transfers.filter((t) => t.status === 'transferring');

  const renderVolumeCard = (vol: StorageVolume | undefined, fallbackTitle: string, key: 'internal' | 'microsd') => {
    if (!vol) {
      return (
        <div className="card">
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <h4 style={{ margin: 0 }}>{fallbackTitle}</h4>
            <span className="badge badge-muted">awaiting report</span>
          </div>
          <p style={{ color: 'var(--muted)', fontSize: '0.85rem', marginTop: 12 }}>
            Waiting for Redmi agent to report real {fallbackTitle} capacity.
          </p>
        </div>
      );
    }

    const pct = vol.totalBytes > 0 ? Math.min(100, Math.round((vol.usedBytes / vol.totalBytes) * 100)) : 0;

    return (
      <div className="card">
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 6 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <HardDrive size={18} color="#3b82f6" />
            <h4 style={{ margin: 0 }}>{vol.label}</h4>
          </div>
          <VolumeBadge status={vol.status} />
        </div>

        <div style={{ fontSize: '0.8rem', color: 'var(--muted)', wordBreak: 'break-all' }}>
          {vol.mountPath || 'Not mounted'} • {vol.adapterType}
        </div>

        <div className="progress-track">
          <div
            className="progress-fill"
            style={{
              width: `${pct}%`,
              background: pct > 90 ? 'var(--danger)' : pct > 75 ? 'var(--warn)' : 'var(--accent)',
            }}
          />
        </div>

        <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: '0.85rem' }}>
          <span>Used: {formatBytes(vol.usedBytes)}</span>
          <span>Free: {formatBytes(vol.availableBytes)}</span>
          <span>Total: {formatBytes(vol.totalBytes)}</span>
        </div>

        {vol.details && typeof vol.details.message === 'string' && !vol.writable && (
          <div style={{ marginTop: 10, fontSize: '0.8rem', color: '#fcd34d' }}>
            {vol.details.message}
          </div>
        )}

        <div style={{ marginTop: 14 }}>
          <button
            className="btn-secondary"
            disabled={!vol.readable}
            onClick={() => onOpenVolume(primaryDevice.id, key)}
          >
            Browse {vol.label}
          </button>
        </div>
      </div>
    );
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 20 }}>
      <div className="card" style={{ display: 'flex', flexWrap: 'wrap', justifyContent: 'space-between', alignItems: 'center', gap: 14 }}>
        <div>
          <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
            <Smartphone size={22} color="#3b82f6" />
            <h3 style={{ margin: 0 }}>{primaryDevice.deviceName}</h3>
            {primaryDevice.status === 'online' ? (
              <span className="badge badge-ok">
                <Wifi size={12} /> Online
              </span>
            ) : (
              <span className="badge badge-danger">
                <WifiOff size={12} /> {primaryDevice.status}
              </span>
            )}
          </div>
          <div style={{ color: 'var(--muted)', fontSize: '0.82rem', marginTop: 6 }}>
            ID: <code>{primaryDevice.id}</code> • Agent v{primaryDevice.agentVersion || '—'} • Last sync: {formatTime(primaryDevice.lastSyncAt || primaryDevice.lastSeenAt)}
          </div>
        </div>

        <div style={{ display: 'flex', alignItems: 'center', gap: 14 }}>
          <div style={{ textAlign: 'right' }}>
            <div style={{ fontSize: '0.75rem', color: 'var(--muted)' }}>Total Available</div>
            <div style={{ fontSize: '1.15rem', fontWeight: 700 }}>{formatBytes(totalAvailableBytes)}</div>
          </div>
          <button
            className="btn-secondary"
            disabled={primaryDevice.status !== 'online'}
            onClick={() => onRefreshDevice(primaryDevice.id)}
          >
            <RefreshCw size={14} style={{ verticalAlign: 'middle', marginRight: 6 }} />
            Refresh
          </button>
        </div>
      </div>

      <div className="grid-2">
        {renderVolumeCard(internalVol, 'Internal Storage', 'internal')}
        {renderVolumeCard(microSdVol, 'Portable microSD', 'microsd')}
      </div>

      <div className="grid-2">
        <div className="card">
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 12 }}>
            <ArrowUpDown size={18} color="#3b82f6" />
            <h4 style={{ margin: 0 }}>Active Transfers ({activeTransfers.length})</h4>
          </div>
          {activeTransfers.length === 0 ? (
            <p style={{ color: 'var(--muted)', fontSize: '0.85rem', margin: 0 }}>No active transfers right now.</p>
          ) : (
            activeTransfers.map((t) => (
              <div key={t.id} style={{ padding: '8px 0', borderBottom: '1px solid var(--border)', fontSize: '0.85rem' }}>
                <div>{t.file_name} ({t.direction})</div>
                <div style={{ color: 'var(--muted)', fontSize: '0.78rem' }}>
                  {formatBytes(t.bytes_transferred)} / {formatBytes(t.total_size)}
                </div>
              </div>
            ))
          )}
        </div>

        <div className="card">
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 12 }}>
            <FileText size={18} color="#3b82f6" />
            <h4 style={{ margin: 0 }}>Recent Files</h4>
          </div>
          {recentFiles.length === 0 ? (
            <p style={{ color: 'var(--muted)', fontSize: '0.85rem', margin: 0 }}>
              Browse a folder in My Files to populate recent file metadata.
            </p>
          ) : (
            recentFiles.slice(0, 6).map((f) => (
              <div
                key={`${f.volumeKey}:${f.relativePath}`}
                style={{
                  display: 'flex',
                  justifyContent: 'space-between',
                  padding: '6px 0',
                  borderBottom: '1px solid var(--border)',
                  fontSize: '0.85rem',
                }}
              >
                <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap', maxWidth: '65%' }}>
                  {f.name}
                </span>
                <span style={{ color: 'var(--muted)' }}>
                  {f.volumeKey} • {formatBytes(f.size)}
                </span>
              </div>
            ))
          )}
        </div>
      </div>
    </div>
  );
};
