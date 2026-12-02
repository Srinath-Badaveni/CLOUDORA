import React, { useEffect, useState } from 'react';
import { Copy, Share2, Trash2 } from 'lucide-react';
import { apiFetch, formatTime } from '../api/client';
import { IconButton } from '../components/Button';
import { Card, StatusPill } from '../components/Card';
import { EmptyState } from '../components/EmptyState';
import { useToast } from '../components/Toast';
import { ShareLink } from '../types';

export const SharesPage: React.FC = () => {
  const [shares, setShares] = useState<ShareLink[]>([]);
  const { showToast } = useToast();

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
    showToast('Share link revoked', 'info');
    load();
  };

  const copyLink = async (url: string) => {
    await navigator.clipboard.writeText(url);
    showToast('Share URL copied to clipboard', 'ok');
  };

  return (
    <Card style={{ padding: shares.length === 0 ? 20 : 0, overflowX: 'auto' }}>
      {shares.length === 0 ? (
        <EmptyState
          icon={<Share2 size={24} strokeWidth={1.75} />}
          title="No Shared Links Yet"
          description="Create an encrypted share link with a passcode from any file in My Files."
        />
      ) : (
        <table className="c-table">
          <thead>
            <tr>
              <th>File</th>
              <th>Volume</th>
              <th>Expires</th>
              <th>Status</th>
              <th style={{ textAlign: 'right' }}>Actions</th>
            </tr>
          </thead>
          <tbody>
            {shares.map((s) => {
              const url = `${window.location.origin}/api/share/${s.token}`;
              const revoked = Boolean(s.revoked_at);
              return (
                <tr key={s.token}>
                  <td style={{ fontWeight: 500 }}>{s.file_name}</td>
                  <td>
                    <StatusPill tone="muted">{s.volume_key === 'microsd' ? 'SD Card' : 'Internal'}</StatusPill>
                  </td>
                  <td className="tabular-nums" style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>
                    {formatTime(s.expires_at)}
                  </td>
                  <td>
                    <StatusPill tone={revoked ? 'danger' : 'ok'} dot>
                      {revoked ? 'revoked' : 'active'}
                    </StatusPill>
                  </td>
                  <td style={{ textAlign: 'right' }}>
                    <div style={{ display: 'inline-flex', gap: 6 }}>
                      <IconButton
                        aria-label={`Copy share link for ${s.file_name}`}
                        title="Copy link"
                        onClick={() => copyLink(url)}
                        style={{ width: 34, height: 34 }}
                      >
                        <Copy size={14} strokeWidth={1.75} />
                      </IconButton>
                      {!revoked && (
                        <IconButton
                          variant="danger"
                          aria-label={`Revoke share link for ${s.file_name}`}
                          title="Revoke"
                          onClick={() => revoke(s.token)}
                          style={{ width: 34, height: 34 }}
                        >
                          <Trash2 size={14} strokeWidth={1.75} />
                        </IconButton>
                      )}
                    </div>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      )}
    </Card>
  );
};
