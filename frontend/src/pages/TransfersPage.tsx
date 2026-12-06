import React, { useCallback, useEffect, useState } from 'react';
import { AlertTriangle, ArrowDownLeft, ArrowUpDown, ArrowUpRight, CheckCircle2, Clock, Database, RefreshCw, XCircle } from 'lucide-react';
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

interface DeliveryJob {
  id: string;
  dest_device_id: string;
  provider: string | null;
  encrypted_size: number;
  status: string;
  expires_at?: string;
  last_error?: string | null;
  exceeds_free_allowance?: boolean;
}

interface UsageSummary {
  tigris: {
    configured: boolean;
    activeBytes: number;
    activeJobs: number;
    budgetBytes: number;
    remainingBytes: number;
    classARequests: number;
    classALimit: number;
    classBRequests: number;
    classBLimit: number;
  };
  dbbyte?: {
    configured: boolean;
    activeBytes: number;
    activeJobs: number;
    budgetBytes: number;
    remainingBytes: number;
    classARequests: number;
    classALimit: number;
    classBRequests: number;
    classBLimit: number;
  };
  filebase?: {
    configured: boolean;
    activeBytes: number;
    cachedObjects: number;
    activeJobs: number;
    budgetBytes: number;
    remainingBytes: number;
  };
  b2EmergencyFallback: {
    enabled: boolean;
    configured: boolean;
    activeBytes: number;
    activeJobs: number;
  };
  warnings: string[];
  retentionDays: number;
}

export const TransfersPage: React.FC<Props> = ({ transfers, onReload }) => {
  const [filter, setFilter] = useState<'all' | 'transferring' | 'completed' | 'failed'>('all');
  const [usage, setUsage] = useState<UsageSummary | null>(null);
  const [deliveryJobs, setDeliveryJobs] = useState<DeliveryJob[]>([]);
  const { showToast } = useToast();

  const loadDeliveryStatus = useCallback(async () => {
    try {
      const [u, j] = await Promise.all([
        apiFetch<UsageSummary>('/api/delivery/usage'),
        apiFetch<{ jobs: DeliveryJob[] }>('/api/delivery/jobs'),
      ]);
      setUsage(u);
      setDeliveryJobs(j.jobs || []);
    } catch {
      // Non-blocking if delivery monitor unavailable
    }
  }, []);

  useEffect(() => {
    loadDeliveryStatus();
  }, [loadDeliveryStatus]);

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

          <Button
            variant="secondary"
            size="sm"
            onClick={() => {
              onReload();
              loadDeliveryStatus();
            }}
          >
            <RefreshCw size={14} strokeWidth={1.75} />
            Refresh
          </Button>
        </div>
      </Card>

      {usage && (
        <Card>
          <div style={{ display: 'flex', flexWrap: 'wrap', justifyContent: 'space-between', alignItems: 'center', gap: 12, marginBottom: 12 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              <Database size={18} strokeWidth={1.75} />
              <strong>Temporary Staging Pool (Tigris Primary)</strong>
            </div>
            <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
              <StatusPill tone={usage.tigris.configured ? 'ok' : 'warn'}>
                {usage.tigris.configured ? 'Tigris Configured' : 'Tigris Not Configured'}
              </StatusPill>
              {usage.dbbyte && (
                <StatusPill tone={usage.dbbyte.configured ? 'ok' : 'accent'}>
                  {usage.dbbyte.configured ? 'DBByte Overflow Ready' : 'DBByte Off'}
                </StatusPill>
              )}
              {usage.filebase && (
                <StatusPill tone={usage.filebase.configured ? 'ok' : 'accent'}>
                  {usage.filebase.configured ? `Filebase LRU (${usage.filebase.cachedObjects} cached)` : 'Filebase Off'}
                </StatusPill>
              )}
              <StatusPill tone={usage.b2EmergencyFallback.enabled ? 'warn' : 'accent'}>
                B2 Emergency Fallback: {usage.b2EmergencyFallback.enabled ? 'Enabled' : 'Disabled'}
              </StatusPill>
            </div>
          </div>

          <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(180px, 1fr))', gap: 12, marginBottom: 12 }}>
            <div>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Tigris Active Staging</div>
              <div style={{ fontWeight: 600 }}>
                {formatBytes(usage.tigris.activeBytes)} / {formatBytes(usage.tigris.budgetBytes)}
              </div>
              <ProgressBar
                percent={usage.tigris.budgetBytes > 0 ? Math.min(100, Math.round((usage.tigris.activeBytes / usage.tigris.budgetBytes) * 100)) : 0}
              />
            </div>
            <div>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Monthly Requests (Class A / B)</div>
              <div style={{ fontWeight: 600 }}>
                {usage.tigris.classARequests}/{usage.tigris.classALimit} A · {usage.tigris.classBRequests}/{usage.tigris.classBLimit} B
              </div>
            </div>
            <div>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Pending Offline Deliveries</div>
              <div style={{ fontWeight: 600 }}>
                {deliveryJobs.filter((j) => j.status !== 'DELIVERED' && j.status !== 'EXPIRED').length} active ({usage.retentionDays}-day max retention)
              </div>
            </div>
          </div>

          {usage.warnings.length > 0 && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 6, marginTop: 8 }}>
              {usage.warnings.map((w) => (
                <div key={w} style={{ display: 'flex', alignItems: 'center', gap: 6, color: 'var(--warn)', fontSize: 'var(--text-xs)' }}>
                  <AlertTriangle size={14} />
                  <span>{w}</span>
                </div>
              ))}
            </div>
          )}

          {deliveryJobs.length > 0 && (
            <div style={{ marginTop: 12, display: 'flex', flexDirection: 'column', gap: 6 }}>
              {deliveryJobs.slice(0, 6).map((job) => (
                <div
                  key={job.id}
                  style={{
                    display: 'flex',
                    flexWrap: 'wrap',
                    justifyContent: 'space-between',
                    alignItems: 'center',
                    gap: 8,
                    padding: '8px 10px',
                    borderRadius: 10,
                    background: 'var(--surface-2)',
                    fontSize: 'var(--text-xs)',
                  }}
                >
                  <span>
                    <strong>{job.provider || 'waiting'}</strong> · {formatBytes(job.encrypted_size)} → {job.dest_device_id}
                    {job.last_error ? ` (${job.last_error})` : ''}
                  </span>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                    {job.expires_at && <span style={{ color: 'var(--muted)' }}>Exp {formatTime(job.expires_at)}</span>}
                    {renderStatus(job.status)}
                  </div>
                </div>
              ))}
            </div>
          )}
        </Card>
      )}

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
