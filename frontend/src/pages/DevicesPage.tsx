import React, { useEffect, useState } from 'react';
import { Check, Copy, KeyRound, Plus, QrCode, RefreshCw, ShieldAlert, ShieldCheck, Smartphone, Trash2 } from 'lucide-react';
import QRCode from 'qrcode';
import { apiFetch, formatBytes, formatTime } from '../api/client';
import { BottomSheet } from '../components/BottomSheet';
import { Button, IconButton } from '../components/Button';
import { Card, StatusPill } from '../components/Card';
import { EmptyState } from '../components/EmptyState';
import { ProgressBar } from '../components/StorageRing';
import { useToast } from '../components/Toast';
import { useVault } from '../crypto/vaultContext';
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
  const [confirmAction, setConfirmAction] = useState<{ type: 'revoke' | 'delete'; device: Device } | null>(null);
  const [qrDataUrl, setQrDataUrl] = useState<string>('');
  const { showToast } = useToast();
  const {
    status: vaultStatus,
    identity,
    keyDevices,
    keyVersion,
    encryptionMeta,
    vrk,
    hierarchyInitialized,
    approveDevice,
    approveEnrolledDevice,
    revokeAndRotate,
    revokeEnrolledDevice,
  } = useVault();

  useEffect(() => {
    if (!identity) return;
    const payload = JSON.stringify({
      type: 'cloudora-e2ee-identity-v1',
      deviceId: identity.deviceId,
      fingerprint: identity.fingerprint,
      boxPublicKey: identity.boxPublicKey,
      signPublicKey: identity.signPublicKey,
      origin: window.location.origin,
    });
    QRCode.toDataURL(payload, { width: 160, margin: 1 })
      .then(setQrDataUrl)
      .catch(() => {});
  }, [identity]);

  const handlePair = async (e: React.FormEvent) => {
    e.preventDefault();
    setError('');
    try {
      const res = await apiFetch<{ code: string; expiresAt: string; deviceName: string }>('/api/devices/pair', {
        method: 'POST',
        body: JSON.stringify({ deviceName }),
      });
      setPairingResult(res);
      showToast('One-time pairing code generated', 'ok');
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to create pairing code');
    }
  };

  const runConfirmedAction = async () => {
    if (!confirmAction) return;
    const { type, device } = confirmAction;
    setConfirmAction(null);
    if (type === 'revoke') {
      await apiFetch(`/api/devices/${device.id}/revoke`, { method: 'POST' });
      showToast(`${device.deviceName} revoked`, 'info');
    } else {
      await apiFetch(`/api/devices/${device.id}`, { method: 'DELETE' });
      showToast(`${device.deviceName} deleted`, 'info');
    }
    onReload();
  };

  const handleRefresh = async (id: string) => {
    await apiFetch(`/api/devices/${id}/refresh-storage`, { method: 'POST' });
    showToast('Storage refresh requested', 'info');
    setTimeout(onReload, 600);
  };

  const pairCmd = pairingResult
    ? `npm run pair -- --server ${window.location.origin} --code ${pairingResult.code}`
    : '';

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 18 }}>
      <Card>
        <h3 style={{ marginTop: 0, marginBottom: 6, fontSize: 'var(--text-base)', fontWeight: 600 }}>
          Pair Redmi Storage Agent
        </h3>
        <p style={{ margin: '0 0 14px', fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
          Generate a one-time pairing code for the Cloudora Agent Android app or Termux relay.
        </p>

        <form onSubmit={handlePair} style={{ display: 'flex', gap: 10, flexWrap: 'wrap' }}>
          <input
            type="text"
            className="c-input"
            value={deviceName}
            onChange={(e) => setDeviceName(e.target.value)}
            placeholder="Device Name (e.g. Redmi 9 Power)"
            style={{ flex: 1, minWidth: 220 }}
          />
          <Button type="submit" variant="primary">
            <Plus size={15} strokeWidth={1.75} />
            Generate Pairing Code
          </Button>
        </form>

        {error && <p style={{ color: 'var(--danger)', fontSize: 'var(--text-xs)', marginBottom: 0 }}>{error}</p>}

        {pairingResult && (
          <div
            style={{
              marginTop: 16,
              padding: 14,
              background: 'var(--surface-2)',
              border: '1px solid var(--border)',
              borderRadius: 'var(--radius-control)',
            }}
          >
            <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap', marginBottom: 8 }}>
              <span style={{ fontSize: 'var(--text-sm)' }}>One-Time Pairing Code:</span>
              <strong className="tabular-nums" style={{ color: 'var(--ok)', fontSize: 'var(--text-base)', letterSpacing: '0.04em' }}>
                {pairingResult.code}
              </strong>
              <span style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>
                Expires {formatTime(pairingResult.expiresAt)}
              </span>
            </div>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginBottom: 8 }}>
              Enter the code in Cloudora Agent (Android) or run in <code>android-storage-agent/</code>:
            </div>
            <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
              <code
                style={{
                  flex: 1,
                  padding: '9px 12px',
                  background: 'var(--surface)',
                  border: '1px solid var(--border)',
                  borderRadius: 10,
                  fontSize: 'var(--text-xs)',
                  overflowX: 'auto',
                }}
              >
                {pairCmd}
              </code>
              <IconButton
                aria-label="Copy pairing command"
                onClick={() => {
                  navigator.clipboard.writeText(pairCmd);
                  setCopied(true);
                  showToast('Pairing command copied', 'ok');
                  setTimeout(() => setCopied(false), 2000);
                }}
              >
                {copied ? <Check size={15} strokeWidth={1.75} color="var(--ok)" /> : <Copy size={15} strokeWidth={1.75} />}
              </IconButton>
            </div>
          </div>
        )}
      </Card>

      {devices.length === 0 ? (
        <Card>
          <EmptyState
            icon={<Smartphone size={24} strokeWidth={1.75} />}
            title="No Devices Paired"
            description="Generate a pairing code above and enter it in Cloudora Agent on your phone."
          />
        </Card>
      ) : (
        devices.map((d) => (
          <Card key={d.id}>
            <div style={{ display: 'flex', justifyContent: 'space-between', flexWrap: 'wrap', gap: 12 }}>
              <div>
                <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
                  <h4 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>{d.deviceName}</h4>
                  <StatusPill tone={d.status === 'online' ? 'ok' : d.status === 'revoked' ? 'danger' : 'warn'} dot>
                    {d.status}
                  </StatusPill>
                </div>
                <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginTop: 4 }}>
                  ID <code>{d.id}</code> · Agent v{d.agentVersion || '—'} · Last heartbeat {formatTime(d.lastSeenAt)}
                </div>
              </div>

              <div style={{ display: 'flex', gap: 8 }}>
                <IconButton
                  aria-label={`Refresh ${d.deviceName}`}
                  disabled={d.status !== 'online'}
                  onClick={() => handleRefresh(d.id)}
                >
                  <RefreshCw size={15} strokeWidth={1.75} />
                </IconButton>
                {d.status !== 'revoked' && (
                  <Button
                    variant="danger"
                    size="sm"
                    onClick={() => setConfirmAction({ type: 'revoke', device: d })}
                  >
                    <ShieldAlert size={14} strokeWidth={1.75} />
                    Revoke
                  </Button>
                )}
                <IconButton
                  variant="danger"
                  aria-label={`Delete ${d.deviceName}`}
                  onClick={() => setConfirmAction({ type: 'delete', device: d })}
                >
                  <Trash2 size={15} strokeWidth={1.75} />
                </IconButton>
              </div>
            </div>

            {d.volumes.length > 0 && (
              <div style={{ marginTop: 14, display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(240px, 1fr))', gap: 12 }}>
                {d.volumes.map((v) => {
                  const pct = v.totalBytes > 0 ? Math.min(100, Math.round((v.usedBytes / v.totalBytes) * 100)) : 0;
                  return (
                    <div
                      key={v.volumeKey}
                      style={{
                        background: 'var(--surface-2)',
                        padding: 12,
                        borderRadius: 'var(--radius-control)',
                        border: '1px solid var(--border)',
                        display: 'flex',
                        flexDirection: 'column',
                        gap: 8,
                      }}
                    >
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', fontSize: 'var(--text-sm)', fontWeight: 600 }}>
                        <span>{v.label}</span>
                        <StatusPill tone={v.status === 'writable' || v.status === 'mounted' ? 'ok' : 'warn'}>{v.status}</StatusPill>
                      </div>
                      <ProgressBar percent={pct} />
                      <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                        Path: {v.mountPath || '—'}
                      </div>
                      <div className="tabular-nums" style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                        Free {formatBytes(v.availableBytes)} of {formatBytes(v.totalBytes)} · Readable: {String(v.readable)} · Writable: {String(v.writable)}
                      </div>
                    </div>
                  );
                })}
              </div>
            )}
          </Card>
        ))
      )}

      <Card>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 10, marginBottom: 12 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <KeyRound size={18} color="var(--accent)" />
            <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>
              E2EE Cryptographic Device Identities (Key v{keyVersion})
            </h3>
          </div>
          <StatusPill tone={vaultStatus === 'unlocked' ? 'ok' : 'warn'}>
            {vaultStatus === 'unlocked' ? 'Vault Unlocked' : vaultStatus}
          </StatusPill>
        </div>

        {identity && (
          <div style={{ display: 'flex', gap: 16, flexWrap: 'wrap', alignItems: 'center', marginBottom: 16, padding: 12, background: 'var(--surface-2)', borderRadius: 10 }}>
            {qrDataUrl && (
              <img src={qrDataUrl} alt="Device E2EE QR Identity" width={110} height={110} style={{ borderRadius: 8, background: '#fff', padding: 4 }} />
            )}
            <div style={{ flex: 1, minWidth: 220 }}>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', display: 'flex', alignItems: 'center', gap: 6 }}>
                <QrCode size={13} /> This Device Safety Fingerprint (Verify before approving)
              </div>
              <div style={{ fontFamily: 'monospace', fontSize: 'var(--text-sm)', fontWeight: 600, marginTop: 4, wordBreak: 'break-all' }}>
                {identity.fingerprint}
              </div>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginTop: 4 }}>
                Device ID: <code>{identity.deviceId}</code>
              </div>
            </div>
          </div>
        )}

        <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
          {keyDevices.map((kd) => (
            <div
              key={kd.deviceId}
              style={{
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
                flexWrap: 'wrap',
                gap: 10,
                padding: '10px 12px',
                borderRadius: 10,
                border: '1px solid var(--border)',
                background: 'var(--surface)',
              }}
            >
              <div>
                <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                  <strong style={{ fontSize: 'var(--text-sm)' }}>{kd.deviceName}</strong>
                  <StatusPill tone={kd.status === 'trusted' ? 'ok' : kd.status === 'revoked' ? 'danger' : 'warn'} dot>
                    {kd.status}
                  </StatusPill>
                  {kd.deviceId === identity?.deviceId && <StatusPill tone="muted">This Device</StatusPill>}
                </div>
                <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', fontFamily: 'monospace', marginTop: 3 }}>
                  FP: {kd.fingerprint} · v{kd.keyVersion}
                </div>
              </div>
              <div style={{ display: 'flex', gap: 8 }}>
                {kd.status === 'pending_approval' && vaultStatus === 'unlocked' && (
                  <Button
                    variant="primary"
                    size="sm"
                    onClick={async () => {
                      await approveDevice(kd);
                      showToast(`Approved ${kd.deviceName} & wrapped Vault Key`, 'ok');
                    }}
                  >
                    <ShieldCheck size={14} /> Approve &amp; Wrap Key
                  </Button>
                )}
                {kd.status !== 'revoked' && kd.deviceId !== identity?.deviceId && vaultStatus === 'unlocked' && (
                  <Button
                    variant="danger"
                    size="sm"
                    onClick={async () => {
                      await revokeAndRotate(kd.deviceId);
                      showToast(`Revoked ${kd.deviceName} & rotated Vault Key`, 'info');
                    }}
                  >
                    <ShieldAlert size={14} /> Revoke &amp; Rotate
                  </Button>
                )}
              </div>
            </div>
          ))}

          {(encryptionMeta?.devices || []).map((ed) => (
            <div
              key={`v3_${ed.deviceId}`}
              style={{
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
                flexWrap: 'wrap',
                gap: 10,
                padding: '10px 12px',
                borderRadius: 10,
                border: '1px solid var(--border)',
                background: 'var(--surface)',
              }}
            >
              <div>
                <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                  <strong style={{ fontSize: 'var(--text-sm)' }}>{ed.deviceName} ({ed.platform})</strong>
                  <StatusPill tone={ed.enrollmentStatus === 'enrolled' ? 'ok' : ed.enrollmentStatus === 'revoked' ? 'danger' : 'warn'} dot>
                    {ed.enrollmentStatus}
                  </StatusPill>
                  <StatusPill tone="muted">
                    {ed.keyWrapAlgorithm || (ed.rsaPublicKey ? 'rsa-oaep-2048+x25519' : 'x25519')}
                  </StatusPill>
                  {ed.deviceId === identity?.deviceId && <StatusPill tone="muted">This Device</StatusPill>}
                </div>
                <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', fontFamily: 'monospace', marginTop: 3 }}>
                  FP: {ed.fingerprint} · ARK v{ed.arkVersion} · {ed.hardwareSecurityLevel}
                </div>
              </div>
              <div style={{ display: 'flex', gap: 8 }}>
                {ed.enrollmentStatus !== 'revoked' && ed.deviceId !== identity?.deviceId && (ed.enrollmentStatus === 'pending_approval' || !ed.hasEnvelope) && (hierarchyInitialized || Boolean(vrk)) && (
                  <Button
                    variant="primary"
                    size="sm"
                    onClick={async () => {
                      try {
                        await approveEnrolledDevice(ed);
                        showToast(`Approved ${ed.deviceName} (${ed.rsaPublicKey ? 'RSA-2048 + X25519' : 'X25519'}) & synced keys`, 'ok');
                      } catch (e) {
                        showToast(e instanceof Error ? e.message : 'Approve failed', 'danger');
                      }
                    }}
                  >
                    <ShieldCheck size={14} /> Approve &amp; Sync Keys
                  </Button>
                )}
                {ed.enrollmentStatus !== 'revoked' && ed.deviceId !== identity?.deviceId && (
                  <Button
                    variant="danger"
                    size="sm"
                    onClick={async () => {
                      await revokeEnrolledDevice(ed.deviceId);
                      showToast(`Revoked ${ed.deviceName}`, 'info');
                    }}
                  >
                    <ShieldAlert size={14} /> Revoke
                  </Button>
                )}
              </div>
            </div>
          ))}
        </div>
      </Card>

      <BottomSheet
        open={Boolean(confirmAction)}
        onClose={() => setConfirmAction(null)}
        maxWidth={440}
        title={confirmAction?.type === 'revoke' ? 'Revoke Device?' : 'Delete Device?'}
      >
        <p style={{ margin: '0 0 16px', color: 'var(--muted)', fontSize: 'var(--text-sm)' }}>
          {confirmAction?.type === 'revoke'
            ? `Revoke "${confirmAction?.device.deviceName}"? Its WebSocket connection will be terminated immediately.`
            : `Delete "${confirmAction?.device.deviceName}" and its cached metadata permanently?`}
        </p>
        <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 10 }}>
          <Button variant="ghost" onClick={() => setConfirmAction(null)}>Cancel</Button>
          <Button variant="danger" onClick={runConfirmedAction}>
            {confirmAction?.type === 'revoke' ? 'Revoke Device' : 'Delete Device'}
          </Button>
        </div>
      </BottomSheet>
    </div>
  );
};
