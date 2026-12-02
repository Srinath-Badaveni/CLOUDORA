import React from 'react';
import { RefreshCw, XCircle } from 'lucide-react';
import { apiFetch, formatBytes, formatTime } from '../api/client';
import { TransferRecord } from '../types';

interface Props {
  transfers: TransferRecord[];
  onReload: () => void;
}

export const TransfersPage: React.FC<Props> = ({ transfers, onReload }) => {
  const handleCancel = async (id: string) => {
    await apiFetch(`/api/transfers/${id}/cancel`, { method: 'POST' });
    onReload();
  };

  return (
    <div className="card">
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 14 }}>
        <h3 style={{ margin: 0 }}>Upload & Transfer Manager</h3>
        <button className="btn-secondary" onClick={onReload}>
          <RefreshCw size={14} style={{ verticalAlign: 'middle', marginRight: 6 }} />
          Refresh
        </button>
      </div>

      {transfers.length === 0 ? (
        <p style={{ color: 'var(--muted)' }}>No transfers recorded yet.</p>
      ) : (
        <div style={{ overflowX: 'auto' }}>
          <table className="table">
            <thead>
              <tr>
                <th>File</th>
                <th>Direction</th>
                <th>Volume</th>
                <th>Size</th>
                <th>Status</th>
                <th>SHA-256</th>
                <th>Time</th>
                <th></th>
              </tr>
            </thead>
            <tbody>
              {transfers.map((t) => (
                <tr key={t.id}>
                  <td>{t.file_name}</td>
                  <td>{t.direction}</td>
                  <td>{t.volume_key}</td>
                  <td>{formatBytes(t.bytes_transferred || t.total_size)}</td>
                  <td>
                    <span className={`badge ${t.status === 'completed' ? 'badge-ok' : t.status === 'failed' ? 'badge-danger' : 'badge-warn'}`}>
                      {t.status}
                    </span>
                    {t.error_message && <div style={{ fontSize: '0.75rem', color: '#fca5a5' }}>{t.error_message}</div>}
                  </td>
                  <td style={{ fontFamily: 'monospace', fontSize: '0.75rem', color: 'var(--muted)' }}>
                    {t.sha256 ? `${t.sha256.slice(0, 12)}...` : '—'}
                  </td>
                  <td style={{ color: 'var(--muted)' }}>{formatTime(t.created_at)}</td>
                  <td>
                    {t.status === 'transferring' && (
                      <button className="btn-danger" style={{ padding: '4px 8px' }} onClick={() => handleCancel(t.id)}>
                        <XCircle size={13} />
                      </button>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
};
