import React, { useState } from 'react';
import { ArrowDownLeft, ArrowUpDown, ArrowUpRight, CheckCircle2, Clock, RefreshCw, XCircle } from 'lucide-react';
import { apiFetch, formatBytes, formatTime } from '../api/client';
import { Button, IconButton } from '../components/Button';
import { Card, StatusPill } from '../components/Card';
import { SegmentedControl } from '../components/Chip';
import { EmptyState } from '../components/EmptyState';
import { ProgressBar } from '../components/StorageRing';
import { useToast } from '../components/Toast';
import { TransferRecord } from '../types';

interface Props {
  transfers: TransferRecord[];
  onReload: () => void;
}

export const TransfersPage: React.FC<Props> = ({ transfers, onReload }) => {
  const [filter, setFilter] = useState<'all' | 'transferring' | 'completed' | 'failed'>('all');
  const { showToast } = useToast();

  const handleCancel = async (id: string) => {
    try {
      await apiFetch(`/api/transfers/${id}/cancel`, { method: 'POST' });
      showToast('Transfer cancelled', 'info');
      onReload();
    } catch (err) {
      showToast(err instanceof Error ? err.message : 'Failed to cancel transfer', 'danger');
    }
  };

  const filtered = transfers.filter((t) => (filter === 'all' ? true : t.status === filter));

  const renderStatus = (status: string) => {
    if (status === 'completed') {
      return (
        <StatusPill tone="ok">
          <CheckCircle2 size={12} strokeWidth={1.75} />
          completed
        </StatusPill>
      );
    }
    if (status === 'failed' || status === 'cancelled') {
      return <StatusPill tone="danger">{status}</StatusPill>;
    }
    return (
      <StatusPill tone="warn">
        <Clock size={12} strokeWidth={1.75} />
        {status}
      </StatusPill>
    );
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      <Card variant="compact">
        <div style={{ display: 'flex', flexWrap: 'wrap', justifyContent: 'space-between', alignItems: 'center', gap: 12 }}>
          <div className="c-scroll-row">
            <SegmentedControl
              ariaLabel="Filter transfers"
              value={filter}
              onChange={setFilter}
              options={[
                { value: 'all', label: `All (${transfers.length})` },
                { value: 'transferring', label: 'Active' },
                { value: 'completed', label: 'Completed' },
                { value: 'failed', label: 'Failed' },
              ]}
            />
          </div>

          <Button variant="secondary" size="sm" onClick={onReload}>
            <RefreshCw size={14} strokeWidth={1.75} />
            Refresh
          </Button>
        </div>
      </Card>

      {filtered.length === 0 ? (
        <Card>
          <EmptyState
            icon={<ArrowUpDown size={24} strokeWidth={1.75} />}
            title="No Transfers Found"
            description="Uploads and downloads with your Redmi device will appear here with real-time progress and SHA-256 verification."
          />
        </Card>
      ) : (
        <>
          <Card className="c-desktop-only" style={{ padding: 0, overflowX: 'auto' }}>
            <table className="c-table">
              <thead>
                <tr>
                  <th>File</th>
                  <th>Type</th>
                  <th>Volume</th>
                  <th>Size</th>
                  <th>Status</th>
                  <th>SHA-256</th>
                  <th>Time</th>
                  <th style={{ textAlign: 'right' }}>Action</th>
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
                        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6, fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                          {t.direction === 'upload' ? (
                            <ArrowUpRight size={14} strokeWidth={1.75} color="var(--accent)" />
                          ) : (
                            <ArrowDownLeft size={14} strokeWidth={1.75} color="var(--ok)" />
                          )}
                          {t.direction}
                        </span>
                      </td>
                      <td>
                        <StatusPill tone="muted">{t.volume_key === 'microsd' ? 'SD Card' : 'Internal'}</StatusPill>
                      </td>
                      <td className="tabular-nums">{formatBytes(t.bytes_transferred || t.total_size)}</td>
                      <td>
                        {renderStatus(t.status)}
                        {t.status === 'transferring' && (
                          <div style={{ marginTop: 6, width: 120 }}>
                            <ProgressBar percent={pct} ariaLabel={`${t.file_name} progress`} />
                          </div>
                        )}
                        {t.error_message && (
                          <div style={{ fontSize: 'var(--text-xs)', color: 'var(--danger)', marginTop: 4 }}>{t.error_message}</div>
                        )}
                      </td>
                      <td style={{ fontFamily: 'monospace', fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                        {t.sha256 ? `${t.sha256.slice(0, 12)}…` : '—'}
                      </td>
                      <td className="tabular-nums" style={{ color: 'var(--muted)', whiteSpace: 'nowrap', fontSize: 'var(--text-xs)' }}>
                        {formatTime(t.created_at)}
                      </td>
                      <td style={{ textAlign: 'right' }}>
                        {t.status === 'transferring' && (
                          <IconButton variant="danger" aria-label={`Cancel ${t.file_name}`} onClick={() => handleCancel(t.id)} style={{ width: 32, height: 32 }}>
                            <XCircle size={14} strokeWidth={1.75} />
                          </IconButton>
                        )}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </Card>

          <div className="c-mobile-only">
            {filtered.map((t) => {
              const pct = t.total_size > 0 ? Math.min(100, Math.round((t.bytes_transferred / t.total_size) * 100)) : 0;
              return (
                <Card key={t.id} variant="compact" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
                  <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', gap: 8 }}>
                    <div style={{ display: 'flex', alignItems: 'center', gap: 8, minWidth: 0 }}>
                      {t.direction === 'upload' ? (
                        <ArrowUpRight size={16} strokeWidth={1.75} color="var(--accent)" />
                      ) : (
                        <ArrowDownLeft size={16} strokeWidth={1.75} color="var(--ok)" />
                      )}
                      <strong style={{ fontSize: 'var(--text-sm)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                        {t.file_name}
                      </strong>
                    </div>
                    {renderStatus(t.status)}
                  </div>

                  <div className="tabular-nums" style={{ display: 'flex', justifyContent: 'space-between', fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                    <span>{t.volume_key === 'microsd' ? 'SD Card' : 'Internal'} · {formatBytes(t.bytes_transferred || t.total_size)}</span>
                    <span>{formatTime(t.created_at)}</span>
                  </div>

                  {t.status === 'transferring' && <ProgressBar percent={pct} />}

                  {t.sha256 && (
                    <div style={{ fontSize: 'var(--text-xs)', fontFamily: 'monospace', color: 'var(--muted)' }}>
                      SHA-256: {t.sha256.slice(0, 18)}…
                    </div>
                  )}

                  {t.error_message && (
                    <div style={{ fontSize: 'var(--text-xs)', color: 'var(--danger)' }}>{t.error_message}</div>
                  )}

                  {t.status === 'transferring' && (
                    <Button variant="danger" size="sm" onClick={() => handleCancel(t.id)} style={{ alignSelf: 'flex-end' }}>
                      Cancel
                    </Button>
                  )}
                </Card>
              );
            })}
          </div>
        </>
      )}
    </div>
  );
};
