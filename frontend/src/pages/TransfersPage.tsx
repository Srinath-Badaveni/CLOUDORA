import React, { useState } from 'react';
import { ArrowDownLeft, ArrowUpRight, CheckCircle2, Clock, RefreshCw, XCircle } from 'lucide-react';
import { apiFetch, formatBytes, formatTime } from '../api/client';
import { TransferRecord } from '../types';

interface Props {
  transfers: TransferRecord[];
  onReload: () => void;
}

export const TransfersPage: React.FC<Props> = ({ transfers, onReload }) => {
  const [filter, setFilter] = useState<'all' | 'transferring' | 'completed' | 'failed'>('all');

  const handleCancel = async (id: string) => {
    await apiFetch(`/api/transfers/${id}/cancel`, { method: 'POST' });
    onReload();
  };

  const filtered = transfers.filter((t) => (filter === 'all' ? true : t.status === filter));

  const statusBadge = (status: string) => {
    if (status === 'completed') return <span className="badge badge-ok"><CheckCircle2 size={12} /> completed</span>;
    if (status === 'failed' || status === 'cancelled') return <span className="badge badge-danger">{status}</span>;
    return <span className="badge badge-warn"><Clock size={12} /> {status}</span>;
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
      <div className="card" style={{ display: 'flex', flexWrap: 'wrap', justifyContent: 'space-between', alignItems: 'center', gap: 12 }}>
        <div className="pill-group">
          {([
            ['all', `All (${transfers.length})`],
            ['transferring', 'Active'],
            ['completed', 'Completed'],
            ['failed', 'Failed'],
          ] as const).map(([key, label]) => (
            <button
              key={key}
              className={`pill-btn ${filter === key ? 'active' : ''}`}
              onClick={() => setFilter(key)}
            >
              {label}
            </button>
          ))}
        </div>

        <button className="btn-secondary" onClick={onReload}>
          <RefreshCw size={14} style={{ verticalAlign: 'middle', marginRight: 6 }} />
          Refresh
        </button>
      </div>

      {filtered.length === 0 ? (
        <div className="card" style={{ textAlign: 'center', padding: 32, color: 'var(--muted)' }}>
          No transfers match this filter.
        </div>
      ) : (
        <>
          {/* Desktop Table */}
          <div className="card desktop-only" style={{ padding: 0, overflowX: 'auto' }}>
            <table className="table">
              <thead>
                <tr>
                  <th>File</th>
                  <th>Type</th>
                  <th>Volume</th>
                  <th>Size</th>
                  <th>Status</th>
                  <th>SHA-256</th>
                  <th>Time</th>
                  <th></th>
                </tr>
              </thead>
              <tbody>
                {filtered.map((t) => {
                  const pct = t.total_size > 0 ? Math.min(100, Math.round((t.bytes_transferred / t.total_size) * 100)) : 0;
                  return (
                    <tr key={t.id}>
                      <td style={{ fontWeight: 500, maxWidth: 240, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                        {t.file_name}
                      </td>
                      <td>
                        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5, fontSize: '0.82rem', color: 'var(--muted)' }}>
                          {t.direction === 'upload' ? <ArrowUpRight size={14} color="#2563eb" /> : <ArrowDownLeft size={14} color="#059669" />}
                          {t.direction}
                        </span>
                      </td>
                      <td>
                        <span className="badge badge-muted">{t.volume_key === 'microsd' ? 'SD Card' : 'Internal'}</span>
                      </td>
                      <td>{formatBytes(t.bytes_transferred || t.total_size)}</td>
                      <td>
                        {statusBadge(t.status)}
                        {t.status === 'transferring' && (
                          <div className="progress-track" style={{ margin: '6px 0 0', width: 110 }}>
                            <div className="progress-fill" style={{ width: `${pct}%` }} />
                          </div>
                        )}
                        {t.error_message && <div style={{ fontSize: '0.75rem', color: 'var(--danger)', marginTop: 4 }}>{t.error_message}</div>}
                      </td>
                      <td style={{ fontFamily: 'monospace', fontSize: '0.76rem', color: 'var(--muted)' }}>
                        {t.sha256 ? `${t.sha256.slice(0, 12)}…` : '—'}
                      </td>
                      <td style={{ color: 'var(--muted)', whiteSpace: 'nowrap' }}>{formatTime(t.created_at)}</td>
                      <td>
                        {t.status === 'transferring' && (
                          <button className="btn-danger" style={{ padding: '4px 8px' }} onClick={() => handleCancel(t.id)} title="Cancel">
                            <XCircle size={13} />
                          </button>
                        )}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>

          {/* Mobile Cards */}
          <div className="mobile-only">
            {filtered.map((t) => {
              const pct = t.total_size > 0 ? Math.min(100, Math.round((t.bytes_transferred / t.total_size) * 100)) : 0;
              return (
                <div key={t.id} className="card" style={{ padding: 14, display: 'flex', flexDirection: 'column', gap: 8 }}>
                  <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', gap: 8 }}>
                    <div style={{ display: 'flex', alignItems: 'center', gap: 8, minWidth: 0 }}>
                      {t.direction === 'upload' ? <ArrowUpRight size={16} color="#2563eb" /> : <ArrowDownLeft size={16} color="#059669" />}
                      <strong style={{ fontSize: '0.9rem', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                        {t.file_name}
                      </strong>
                    </div>
                    {statusBadge(t.status)}
                  </div>

                  <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: '0.8rem', color: 'var(--muted)' }}>
                    <span>{t.volume_key === 'microsd' ? 'SD Card' : 'Internal'} • {formatBytes(t.bytes_transferred || t.total_size)}</span>
                    <span>{formatTime(t.created_at)}</span>
                  </div>

                  {t.status === 'transferring' && (
                    <div className="progress-track" style={{ margin: '2px 0' }}>
                      <div className="progress-fill" style={{ width: `${pct}%` }} />
                    </div>
                  )}

                  {t.sha256 && (
                    <div style={{ fontSize: '0.74rem', fontFamily: 'monospace', color: 'var(--muted)' }}>
                      SHA-256: {t.sha256.slice(0, 18)}…
                    </div>
                  )}

                  {t.error_message && (
                    <div style={{ fontSize: '0.78rem', color: 'var(--danger)' }}>{t.error_message}</div>
                  )}

                  {t.status === 'transferring' && (
                    <button className="btn-danger" style={{ alignSelf: 'flex-end', padding: '5px 10px' }} onClick={() => handleCancel(t.id)}>
                      Cancel
                    </button>
                  )}
                </div>
              );
            })}
          </div>
        </>
      )}
    </div>
  );
};
