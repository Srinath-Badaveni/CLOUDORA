import React, { useEffect, useState } from 'react';
import { Copy, Trash2 } from 'lucide-react';
import { apiFetch, formatTime } from '../api/client';
import { ShareLink } from '../types';

export const SharesPage: React.FC = () => {
  const [shares, setShares] = useState<ShareLink[]>([]);

  const load = () => {
    apiFetch<{ shares: ShareLink[] }>('/api/files/shares')
      .then((d) => setShares(d.shares))
      .catch(() => {});
  };

  useEffect(() => {
    load();
  }, []);

  const revoke = async (token: string) => {
    await apiFetch(`/api/files/shares/${token}`, { method: 'DELETE' });
    load();
  };

  return (
    <div className="card">
      <h3 style={{ marginTop: 0 }}>Shared Files</h3>
      {shares.length === 0 ? (
        <p style={{ color: 'var(--muted)' }}>No shared links created yet. Use the Share icon on any file in My Files.</p>
      ) : (
        <table className="table">
          <thead>
            <tr>
              <th>File</th>
              <th>Volume</th>
              <th>Expires</th>
              <th>Status</th>
              <th>Actions</th>
            </tr>
          </thead>
          <tbody>
            {shares.map((s) => {
              const url = `${window.location.origin}/api/share/${s.token}`;
              const revoked = Boolean(s.revoked_at);
              return (
                <tr key={s.token}>
                  <td>{s.file_name}</td>
                  <td>{s.volume_key}</td>
                  <td style={{ color: 'var(--muted)' }}>{formatTime(s.expires_at)}</td>
                  <td>
                    <span className={`badge ${revoked ? 'badge-danger' : 'badge-ok'}`}>
                      {revoked ? 'revoked' : 'active'}
                    </span>
                  </td>
                  <td>
                    <button className="btn-secondary" style={{ padding: '4px 8px', marginRight: 6 }} onClick={() => navigator.clipboard.writeText(url)}>
                      <Copy size={13} />
                    </button>
                    {!revoked && (
                      <button className="btn-danger" style={{ padding: '4px 8px' }} onClick={() => revoke(s.token)}>
                        <Trash2 size={13} />
                      </button>
                    )}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      )}
    </div>
  );
};
