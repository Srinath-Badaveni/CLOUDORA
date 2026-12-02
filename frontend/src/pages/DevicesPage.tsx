import React, { useState } from 'react';
import { Plus, RefreshCw, ShieldAlert, Trash2, Copy, Check } from 'lucide-react';
import { apiFetch, formatBytes, formatTime } from '../api/client';
import { Device } from '../types';

interface Props {
  devices: Device[];
  onReload: () => void;
}

export const DevicesPage: React.FC<Props> = ({ devices, onReload }) => {
  const [deviceName, setDeviceName] = useState('Redmi 9 Power');
  const [pairingResult, setPairingResult] = useState<{ code: string; expiresAt: string; deviceName: string } | null>(null);
  const [copied, setCopied] = useState(false);
  const [error, setError] = useState('');

  const handlePair = async (e: React.FormEvent) => {
    e.preventDefault();
    setError('');
    try {
      const res = await apiFetch<{ code: string; expiresAt: string; deviceName: string }>('/api/devices/pair', {
        method: 'POST',
        body: JSON.stringify({ deviceName }),
      });
      setPairingResult(res);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to create pairing code');
    }
  };

  const handleRevoke = async (id: string) => {
    if (!confirm('Revoke this device? Its WebSocket connection will be terminated immediately.')) return;
    await apiFetch(`/api/devices/${id}/revoke`, { method: 'POST' });
    onReload();
  };

  const handleDelete = async (id: string) => {
    if (!confirm('Delete this device record and its cached metadata?')) return;
    await apiFetch(`/api/devices/${id}`, { method: 'DELETE' });
    onReload();
  };

  const handleRefresh = async (id: string) => {
    await apiFetch(`/api/devices/${id}/refresh-storage`, { method: 'POST' });
    setTimeout(onReload, 600);
  };

  const pairCmd = pairingResult
    ? `npm run pair -- --server ${window.location.origin} --code ${pairingResult.code}`
    : '';

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 18 }}>
      <div className="card">
        <h3 style={{ marginTop: 0 }}>Pair Redmi Storage Agent</h3>
        <form onSubmit={handlePair} style={{ display: 'flex', gap: 10, flexWrap: 'wrap' }}>
          <input
            type="text"
            value={deviceName}
            onChange={(e) => setDeviceName(e.target.value)}
            placeholder="Device Name (e.g. Redmi 9 Power)"
            style={{ flex: 1, minWidth: 220 }}
          />
          <button type="submit" className="btn-primary">
            <Plus size={14} style={{ verticalAlign: 'middle', marginRight: 6 }} />
            Generate Pairing Code
          </button>
        </form>
        {error && <p style={{ color: '#fca5a5', fontSize: '0.85rem' }}>{error}</p>}

        {pairingResult && (
          <div
            style={{
              marginTop: 16,
              padding: 14,
              background: 'var(--bg)',
              border: '1px solid var(--border)',
              borderRadius: 8,
            }}
          >
            <div style={{ fontSize: '0.9rem', marginBottom: 6 }}>
              One-Time Pairing Code: <strong style={{ color: '#6ee7b7', fontSize: '1.05rem' }}>{pairingResult.code}</strong>
              <span style={{ color: 'var(--muted)', marginLeft: 10, fontSize: '0.8rem' }}>
                Expires {formatTime(pairingResult.expiresAt)}
              </span>
            </div>
            <div style={{ fontSize: '0.82rem', color: 'var(--muted)', marginBottom: 8 }}>
              Run this inside <code>android-storage-agent/</code> on your Redmi (Termux):
            </div>
            <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
              <code style={{ flex: 1, padding: 8, background: 'var(--surface)', borderRadius: 6, fontSize: '0.8rem', overflowX: 'auto' }}>
                {pairCmd}
              </code>
              <button
                className="btn-secondary"
                onClick={() => {
                  navigator.clipboard.writeText(pairCmd);
                  setCopied(true);
                  setTimeout(() => setCopied(false), 2000);
                }}
              >
                {copied ? <Check size={14} /> : <Copy size={14} />}
              </button>
            </div>
          </div>
        )}
      </div>

      {devices.map((d) => (
        <div key={d.id} className="card">
          <div style={{ display: 'flex', justifyContent: 'space-between', flexWrap: 'wrap', gap: 12 }}>
            <div>
              <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
                <h4 style={{ margin: 0 }}>{d.deviceName}</h4>
                <span className={`badge ${d.status === 'online' ? 'badge-ok' : d.status === 'revoked' ? 'badge-danger' : 'badge-warn'}`}>
                  {d.status}
                </span>
              </div>
              <div style={{ fontSize: '0.8rem', color: 'var(--muted)', marginTop: 4 }}>
                ID: <code>{d.id}</code> • Agent: v{d.agentVersion || '—'} • Last heartbeat: {formatTime(d.lastSeenAt)}
              </div>
            </div>

            <div style={{ display: 'flex', gap: 8 }}>
              <button className="btn-secondary" disabled={d.status !== 'online'} onClick={() => handleRefresh(d.id)}>
                <RefreshCw size={14} />
              </button>
              {d.status !== 'revoked' && (
                <button className="btn-danger" onClick={() => handleRevoke(d.id)}>
                  <ShieldAlert size={14} style={{ verticalAlign: 'middle', marginRight: 4 }} />
                  Revoke
                </button>
              )}
              <button className="btn-danger" onClick={() => handleDelete(d.id)}>
                <Trash2 size={14} />
              </button>
            </div>
          </div>

          {d.volumes.length > 0 && (
            <div style={{ marginTop: 14, display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(240px, 1fr))', gap: 10 }}>
              {d.volumes.map((v) => (
                <div key={v.volumeKey} style={{ background: 'var(--bg)', padding: 12, borderRadius: 8, border: '1px solid var(--border)' }}>
                  <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: '0.85rem', fontWeight: 600 }}>
                    <span>{v.label}</span>
                    <span>{v.status}</span>
                  </div>
                  <div style={{ fontSize: '0.78rem', color: 'var(--muted)', marginTop: 4 }}>
                    Path: {v.mountPath || '—'}
                  </div>
                  <div style={{ fontSize: '0.78rem', color: 'var(--muted)', marginTop: 2 }}>
                    Free {formatBytes(v.availableBytes)} of {formatBytes(v.totalBytes)} • Readable: {String(v.readable)} • Writable: {String(v.writable)}
                  </div>
                </div>
              ))}
            </div>
          )}
        </div>
      ))}
    </div>
  );
};
