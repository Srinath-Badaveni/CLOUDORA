import React, { useState } from 'react';
import {
  AlertTriangle, CheckCircle2, KeyRound, Lock, RefreshCw, Shield, Smartphone,
} from 'lucide-react';
import { formatTime } from '../api/client';
import { useVault } from '../crypto/vaultContext';
import { Button } from './Button';
import { Card, StatusPill } from './Card';
import { useToast } from './Toast';

export const SecurityDashboard: React.FC = () => {
  const vault = useVault();
  const { showToast } = useToast();
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState('');
  const [recoveryPwInput, setRecoveryPwInput] = useState('');
  const [restoreSecretInput, setRestoreSecretInput] = useState('');
  const [restorePwInput, setRestorePwInput] = useState('');

  const meta = vault.encryptionMeta;
  const backups = meta?.recoveryBackups || [];
  const hasSecretBackup = backups.some((b) => b.method === 'recovery_secret');
  const hasPasswordBackup = backups.some((b) => b.method === 'password');
  const hasAnyBackup = hasSecretBackup || hasPasswordBackup || vault.hasRecovery;

  const activeVaults = (meta?.vaults || []).filter((v) => v.status === 'active');
  const rotatingVaults = (meta?.vaults || []).filter((v) => v.status === 'rotating');
  const devices = meta?.devices || [];
  const events = meta?.securityEvents || [];

  const handleInitHierarchy = async () => {
    setBusy(true);
    setErr('');
    try {
      await vault.initializeHierarchy(recoveryPwInput.trim() || undefined);
      setRecoveryPwInput('');
      showToast('Hierarchical ARK & 4 Vault Keys initialized', 'ok');
    } catch (e) {
      setErr(e instanceof Error ? e.message : 'Failed to initialize hierarchy');
    } finally {
      setBusy(false);
    }
  };

  const handleRotateVault = async (vaultId: string) => {
    setBusy(true);
    setErr('');
    try {
      const res = await vault.rotateVault(vaultId);
      showToast(`Rotated ${vaultId} to v${res.newKeyVersion}`, 'ok');
    } catch (e) {
      setErr(e instanceof Error ? e.message : 'Vault rotation failed');
    } finally {
      setBusy(false);
    }
  };

  const handleRetireVault = async (vaultId: string, ver: number) => {
    setBusy(true);
    setErr('');
    try {
      await vault.retireVaultVersion(vaultId, ver);
      showToast(`Retired ${vaultId} v${ver}`, 'ok');
    } catch (e) {
      setErr(e instanceof Error ? e.message : 'Retire failed');
    } finally {
      setBusy(false);
    }
  };

  const handleRotateArk = async () => {
    setBusy(true);
    setErr('');
    try {
      const res = await vault.rotateAccountRoot();
      showToast(`Account Root Key rotated to v${res.newArkVersion}. Save the new recovery secret!`, 'ok');
    } catch (e) {
      setErr(e instanceof Error ? e.message : 'Root rotation failed');
    } finally {
      setBusy(false);
    }
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      {/* A. Encryption Overview */}
      <Card style={{ padding: 20 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 10, marginBottom: 12 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
            <Shield size={19} color="var(--accent)" />
            <div>
              <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>
                Compartmentalized E2EE Security Overview
              </h3>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                Format: <code>{meta?.encryptionFormat || 'e2ee-v2'}</code> · ARK v{vault.arkVersion || meta?.arkVersion || 0} · Web keystore: non-extractable AES-256-GCM (IndexedDB)
              </div>
            </div>
          </div>
          <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
            <StatusPill tone={vault.hierarchyInitialized ? 'ok' : 'warn'}>
              {vault.hierarchyInitialized ? 'ARK + 4 Vaults Active' : 'Legacy Single-VRK'}
            </StatusPill>
            <Button variant="secondary" size="sm" onClick={() => vault.refreshVault()} disabled={busy}>
              <RefreshCw size={14} />
              Refresh
            </Button>
          </div>
        </div>

        <div
          style={{
            display: 'grid',
            gridTemplateColumns: 'repeat(auto-fit, minmax(150px, 1fr))',
            gap: 10,
            marginBottom: 12,
          }}
        >
          <div style={{ padding: 10, borderRadius: 8, border: '1px solid var(--border)' }}>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Active Vaults</div>
            <div style={{ fontWeight: 700, fontSize: 'var(--text-base)' }}>{meta?.stats.activeVaults ?? activeVaults.length}</div>
          </div>
          <div style={{ padding: 10, borderRadius: 8, border: '1px solid var(--border)' }}>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>V3 Encrypted Files</div>
            <div style={{ fontWeight: 700, fontSize: 'var(--text-base)' }}>{meta?.stats.v3EncryptedFiles ?? 0}</div>
          </div>
          <div style={{ padding: 10, borderRadius: 8, border: '1px solid var(--border)' }}>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Legacy Files (Readable)</div>
            <div style={{ fontWeight: 700, fontSize: 'var(--text-base)' }}>{meta?.stats.legacyFiles ?? 0}</div>
          </div>
          <div style={{ padding: 10, borderRadius: 8, border: '1px solid var(--border)' }}>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Recovery Backups</div>
            <div style={{ fontWeight: 700, fontSize: 'var(--text-base)' }}>
              {hasSecretBackup && hasPasswordBackup ? 'Dual (Secret + PW)' : hasAnyBackup ? 'Partial' : 'None'}
            </div>
          </div>
        </div>

        {!hasAnyBackup && (
          <div
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: 8,
              padding: 10,
              borderRadius: 8,
              border: '1px solid var(--danger)',
              color: 'var(--danger)',
              fontSize: 'var(--text-xs)',
              marginBottom: 10,
            }}
          >
            <AlertTriangle size={16} />
            <span>
              Warning: No ARK recovery backup is saved. Losing every enrolled device without a recovery secret or recovery password will permanently prevent decrypting your files.
            </span>
          </div>
        )}

        {err && <p style={{ color: 'var(--danger)', fontSize: 'var(--text-xs)', margin: '0 0 8px' }}>{err}</p>}

        {!vault.hierarchyInitialized ? (
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
            <input
              type="password"
              className="c-input"
              placeholder="Optional recovery password (min 8 chars)"
              value={recoveryPwInput}
              onChange={(e) => setRecoveryPwInput(e.target.value)}
              style={{ flex: 1, minWidth: 220 }}
            />
            <Button variant="primary" size="sm" disabled={busy} onClick={handleInitHierarchy}>
              <KeyRound size={14} />
              {busy ? 'Initializing...' : 'Upgrade to ARK + 4 Vaults'}
            </Button>
          </div>
        ) : (
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
            <Button variant="secondary" size="sm" disabled={busy} onClick={handleRotateArk}>
              Rotate Account Root Key (ARK)
            </Button>
          </div>
        )}
      </Card>

      {/* B. Category Vault Management */}
      {vault.hierarchyInitialized && (
        <Card style={{ padding: 20 }}>
          <h3 style={{ margin: '0 0 8px', fontSize: 'var(--text-base)', fontWeight: 600 }}>
            Compartment Vault Keys (Photos, Videos, Documents, Other)
          </h3>
          <p style={{ margin: '0 0 12px', fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
            Each category has an independent random 256-bit key wrapped by the ARK. Compromising one category key never exposes other vaults.
          </p>
          <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(210px, 1fr))', gap: 10 }}>
            {activeVaults.map((v) => (
              <div key={`${v.vaultId}:v${v.keyVersion}`} style={{ padding: 12, borderRadius: 8, border: '1px solid var(--border)' }}>
                <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 6 }}>
                  <strong style={{ textTransform: 'capitalize' }}>{v.vaultType}</strong>
                  <StatusPill tone="ok">v{v.keyVersion} Active</StatusPill>
                </div>
                <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginBottom: 8 }}>
                  ID: <code>{v.vaultId}</code>
                </div>
                <Button variant="secondary" size="sm" disabled={busy} onClick={() => handleRotateVault(v.vaultId)}>
                  Rotate Vault Key
                </Button>
              </div>
            ))}
          </div>
          {rotatingVaults.length > 0 && (
            <div style={{ marginTop: 12, display: 'flex', flexDirection: 'column', gap: 6 }}>
              <div style={{ fontSize: 'var(--text-xs)', fontWeight: 600, color: 'var(--warn)' }}>
                Previous Key Versions Retained for Migration Verification:
              </div>
              {rotatingVaults.map((v) => (
                <div key={`${v.vaultId}:v${v.keyVersion}`} style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', fontSize: 'var(--text-xs)' }}>
                  <span>
                    <code>{v.vaultId}</code> v{v.keyVersion} ({v.status})
                  </span>
                  <Button variant="ghost" size="sm" disabled={busy} onClick={() => handleRetireVault(v.vaultId, v.keyVersion)}>
                    Retire Version
                  </Button>
                </div>
              ))}
            </div>
          )}
        </Card>
      )}

      {/* C. Device Management & Enrollment Security */}
      {devices.length > 0 && (
        <Card style={{ padding: 20 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 10 }}>
            <Smartphone size={17} />
            <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>Enrolled Encryption Devices</h3>
          </div>
          <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
            {devices.map((d) => (
              <div
                key={d.deviceId}
                style={{
                  display: 'flex',
                  flexWrap: 'wrap',
                  justifyContent: 'space-between',
                  alignItems: 'center',
                  gap: 8,
                  padding: 10,
                  borderRadius: 8,
                  border: '1px solid var(--border)',
                  fontSize: 'var(--text-xs)',
                }}
              >
                <div>
                  <div style={{ fontWeight: 600 }}>
                    {d.deviceName} ({d.platform})
                  </div>
                  <div style={{ color: 'var(--muted)' }}>
                    Custody: <code>{d.keyWrapAlgorithm || (d.rsaPublicKey ? 'rsa-oaep-2048+x25519' : 'x25519')}</code> · Security: <code>{d.hardwareSecurityLevel}</code> · ARK v{d.arkVersion}
                    {d.lastAuthorizedAt ? ` · Last active ${formatTime(d.lastAuthorizedAt)}` : ''}
                  </div>
                </div>
                <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                  <StatusPill tone={d.enrollmentStatus === 'enrolled' ? 'ok' : d.enrollmentStatus === 'revoked' ? 'danger' : 'warn'}>
                    {d.enrollmentStatus}
                  </StatusPill>
                  {d.enrollmentStatus !== 'revoked' && (d.enrollmentStatus === 'pending_approval' || !d.hasEnvelope) && d.deviceId !== vault.identity?.deviceId && (
                    <Button
                      variant="primary"
                      size="sm"
                      disabled={busy || (!vault.hierarchyInitialized && !vault.vrk)}
                      onClick={async () => {
                        setBusy(true);
                        setErr('');
                        try {
                          await vault.approveEnrolledDevice(d);
                          showToast(`Synced E2EE keys to ${d.deviceName}`, 'ok');
                        } catch (e) {
                          setErr(e instanceof Error ? e.message : 'Approve & Sync failed');
                        } finally {
                          setBusy(false);
                        }
                      }}
                    >
                      Approve &amp; Sync Keys
                    </Button>
                  )}
                  {d.enrollmentStatus !== 'revoked' && (
                    <Button
                      variant="danger"
                      size="sm"
                      disabled={busy}
                      onClick={async () => {
                        setBusy(true);
                        try {
                          await vault.revokeEnrolledDevice(d.deviceId);
                          showToast(`Revoked device ${d.deviceName}`, 'ok');
                        } catch (e) {
                          setErr(e instanceof Error ? e.message : 'Revoke failed');
                        } finally {
                          setBusy(false);
                        }
                      }}
                    >
                      Revoke
                    </Button>
                  )}
                </div>
              </div>
            ))}
          </div>
        </Card>
      )}

      {/* D. Dual ARK Recovery Controls */}
      <Card style={{ padding: 20 }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 10 }}>
          <Lock size={17} />
          <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>
            Zero-Knowledge Recovery (Secret + Password Backup)
          </h3>
        </div>

        {vault.lastRecoverySecret && (
          <div style={{ padding: 12, borderRadius: 8, background: 'var(--surface-2)', marginBottom: 12 }}>
            <div style={{ fontSize: 'var(--text-xs)', fontWeight: 600, marginBottom: 4 }}>
              256-bit Recovery Secret (shown once — store offline safely):
            </div>
            <code style={{ wordBreak: 'break-all', fontSize: 'var(--text-xs)' }}>{vault.lastRecoverySecret}</code>
          </div>
        )}

        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, marginBottom: 12 }}>
          <StatusPill tone={hasSecretBackup ? 'ok' : 'warn'}>
            {hasSecretBackup ? '256-bit Recovery Secret: Saved' : 'Recovery Secret: Missing'}
          </StatusPill>
          <StatusPill tone={hasPasswordBackup ? 'ok' : 'warn'}>
            {hasPasswordBackup ? 'Password Backup (Argon2id): Saved' : 'Password Backup: Not Set'}
          </StatusPill>
        </div>

        {vault.hierarchyInitialized && (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
              <input
                type="password"
                className="c-input"
                placeholder="Set/Update Password Recovery Backup (min 8 chars)"
                value={recoveryPwInput}
                onChange={(e) => setRecoveryPwInput(e.target.value)}
                style={{ flex: 1, minWidth: 220 }}
              />
              <Button
                variant="secondary"
                size="sm"
                disabled={busy || recoveryPwInput.trim().length < 8}
                onClick={async () => {
                  setBusy(true);
                  setErr('');
                  try {
                    await vault.setupPasswordRecovery(recoveryPwInput);
                    setRecoveryPwInput('');
                    showToast('Password recovery backup saved (Argon2id + XChaCha20-Poly1305)', 'ok');
                  } catch (e) {
                    setErr(e instanceof Error ? e.message : 'Failed to save password backup');
                  } finally {
                    setBusy(false);
                  }
                }}
              >
                Save Password Backup
              </Button>
              <Button
                variant="ghost"
                size="sm"
                disabled={busy}
                onClick={async () => {
                  setBusy(true);
                  setErr('');
                  try {
                    await vault.regenerateRecoverySecret();
                    showToast('Regenerated 256-bit Recovery Secret', 'ok');
                  } catch (e) {
                    setErr(e instanceof Error ? e.message : 'Failed to regenerate secret');
                  } finally {
                    setBusy(false);
                  }
                }}
              >
                Regenerate Secret
              </Button>
            </div>

            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
              <input
                type="password"
                className="c-input"
                placeholder="Restore/Verify with 256-bit Recovery Secret"
                value={restoreSecretInput}
                onChange={(e) => setRestoreSecretInput(e.target.value)}
                style={{ flex: 1, minWidth: 200 }}
              />
              <Button
                variant="secondary"
                size="sm"
                disabled={busy || !restoreSecretInput.trim()}
                onClick={async () => {
                  setBusy(true);
                  setErr('');
                  try {
                    await vault.unlockHierarchyWithSecret(restoreSecretInput);
                    setRestoreSecretInput('');
                    showToast('ARK & Vault Keys restored via Recovery Secret', 'ok');
                  } catch (e) {
                    setErr(e instanceof Error ? e.message : 'Invalid recovery secret');
                  } finally {
                    setBusy(false);
                  }
                }}
              >
                Unlock via Secret
              </Button>
            </div>

            {hasPasswordBackup && (
              <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
                <input
                  type="password"
                  className="c-input"
                  placeholder="Restore/Verify with Recovery Password"
                  value={restorePwInput}
                  onChange={(e) => setRestorePwInput(e.target.value)}
                  style={{ flex: 1, minWidth: 200 }}
                />
                <Button
                  variant="secondary"
                  size="sm"
                  disabled={busy || !restorePwInput}
                  onClick={async () => {
                    setBusy(true);
                    setErr('');
                    try {
                      await vault.unlockHierarchyWithPassword(restorePwInput);
                      setRestorePwInput('');
                      showToast('ARK & Vault Keys restored via Password', 'ok');
                    } catch (e) {
                      setErr(e instanceof Error ? e.message : 'Invalid recovery password');
                    } finally {
                      setBusy(false);
                    }
                  }}
                >
                  Unlock via Password
                </Button>
              </div>
            )}
          </div>
        )}
      </Card>

      {/* E. Security Events */}
      {events.length > 0 && (
        <Card style={{ padding: 0, overflowX: 'auto' }}>
          <div style={{ padding: '16px 20px 10px', display: 'flex', alignItems: 'center', gap: 8 }}>
            <CheckCircle2 size={16} color="var(--ok)" />
            <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>Key &amp; Security Events</h3>
          </div>
          <table className="c-table">
            <thead>
              <tr>
                <th>Event</th>
                <th>Device</th>
                <th>Time</th>
              </tr>
            </thead>
            <tbody>
              {events.slice(0, 15).map((ev) => (
                <tr key={ev.id}>
                  <td><code>{ev.eventType}</code></td>
                  <td style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>{ev.deviceId || '—'}</td>
                  <td className="tabular-nums" style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>
                    {formatTime(ev.createdAt)}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </Card>
      )}
    </div>
  );
};
