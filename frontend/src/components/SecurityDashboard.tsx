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
  const [masterPw, setMasterPw] = useState('');
  const [masterPwConfirm, setMasterPwConfirm] = useState('');
  const [rotatePwInput, setRotatePwInput] = useState('');
  const [showEmergency, setShowEmergency] = useState(false);
  const [restoreSecretInput, setRestoreSecretInput] = useState('');

  const meta = vault.encryptionMeta;
  const backups = meta?.recoveryBackups || [];
  const hasSecretBackup = backups.some((b) => b.method === 'recovery_secret');
  const activeVaults = (meta?.vaults || []).filter((v) => v.status === 'active');
  const rotatingVaults = (meta?.vaults || []).filter((v) => v.status === 'rotating');
  const devices = meta?.devices || [];
  const events = meta?.securityEvents || [];

  const handleInitializeMaster = async (e: React.FormEvent) => {
    e.preventDefault();
    if (masterPw.trim().length < 12) {
      setErr('Long Master Password must be at least 12 characters');
      return;
    }
    if (masterPw !== masterPwConfirm) {
      setErr('Passwords do not match');
      return;
    }
    setBusy(true);
    setErr('');
    try {
      await vault.initializeMasterVault(masterPw);
      setMasterPw('');
      setMasterPwConfirm('');
      showToast('Master RSA-2048 + ARK + VRK keys created & saved encrypted locally', 'ok');
    } catch (ex) {
      setErr(ex instanceof Error ? ex.message : 'Failed to initialize master vault');
    } finally {
      setBusy(false);
    }
  };

  const handleUnlockPacket = async (e: React.FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setErr('');
    try {
      await vault.unlockWithMasterPassword(masterPw);
      setMasterPw('');
      showToast('Shared RSA-2048 packet opened — ARK + VRK saved encrypted locally', 'ok');
    } catch (ex) {
      setErr(ex instanceof Error ? ex.message : 'Invalid Long Master Password');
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
    } catch (ex) {
      setErr(ex instanceof Error ? ex.message : 'Vault rotation failed');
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
    } catch (ex) {
      setErr(ex instanceof Error ? ex.message : 'Retire failed');
    } finally {
      setBusy(false);
    }
  };

  const handleRotateArk = async () => {
    if (rotatePwInput.trim().length < 12) {
      setErr('Enter your Long Master Password (min 12 chars) to re-wrap rotated ARK with RSA-2048');
      return;
    }
    setBusy(true);
    setErr('');
    try {
      const res = await vault.rotateAccountRoot(rotatePwInput);
      setRotatePwInput('');
      showToast(`ARK rotated to v${res.newArkVersion} & re-locked with Master RSA-2048`, 'ok');
    } catch (ex) {
      setErr(ex instanceof Error ? ex.message : 'Root rotation failed');
    } finally {
      setBusy(false);
    }
  };

  const statusLabel =
    vault.status === 'unlocked'
      ? 'Master RSA-2048 · ARK + VRK Active'
      : vault.status === 'uninitialized'
      ? 'Not Initialized'
      : vault.status === 'awaiting_master_password'
      ? 'Encrypted Packet Ready — Enter Long Password'
      : vault.status === 'pending_approval'
      ? 'Pending Device Approval'
      : vault.status === 'revoked'
      ? 'Revoked'
      : 'Locked';

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      {/* Unified Master RSA-2048 + ARK + VRK Security Card */}
      <Card style={{ padding: 20 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 10, marginBottom: 12 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
            <Shield size={19} color="var(--accent)" />
            <div>
              <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>
                Master RSA-2048 + Unified ARK &amp; VRK Vault
              </h3>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                ARK v{vault.arkVersion || meta?.arkVersion || 0} · VRK v{vault.keyVersion} · Local storage: IndexedDB AES-256-GCM (non-extractable)
              </div>
            </div>
          </div>
          <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
            <StatusPill tone={vault.status === 'unlocked' ? 'ok' : vault.status === 'revoked' ? 'danger' : 'warn'}>
              {statusLabel}
            </StatusPill>
            <Button variant="secondary" size="sm" onClick={() => vault.refreshVault()} disabled={busy}>
              <RefreshCw size={14} />
              Refresh
            </Button>
          </div>
        </div>

        {err && <p style={{ color: 'var(--danger)', fontSize: 'var(--text-xs)', margin: '0 0 10px' }}>{err}</p>}

        {/* State 1: Uninitialized */}
        {vault.status === 'uninitialized' && (
          <form onSubmit={handleInitializeMaster} style={{ display: 'flex', flexDirection: 'column', gap: 10, maxWidth: 520 }}>
            <p style={{ margin: 0, fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              Create a <strong>Long Master Password (min 12 characters)</strong>. It protects your Master RSA-2048 private key,
              which encrypts both your <code>ARK</code> and <code>VRK</code> before anything is stored or forwarded to other devices.
            </p>
            <input
              type="password"
              className="c-input"
              required
              minLength={12}
              placeholder="Long Master Password (min 12 characters)"
              value={masterPw}
              onChange={(e) => setMasterPw(e.target.value)}
            />
            <input
              type="password"
              className="c-input"
              required
              minLength={12}
              placeholder="Confirm Long Master Password"
              value={masterPwConfirm}
              onChange={(e) => setMasterPwConfirm(e.target.value)}
            />
            <div>
              <Button type="submit" variant="primary" disabled={busy}>
                <KeyRound size={14} />
                {busy ? 'Generating RSA-2048 + ARK + VRK...' : 'Initialize Master RSA-2048 Vault'}
              </Button>
            </div>
          </form>
        )}

        {/* State 2: Pending Approval */}
        {vault.status === 'pending_approval' && (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
            <div style={{ padding: 12, borderRadius: 8, background: 'var(--surface-2)', fontSize: 'var(--text-xs)' }}>
              <div style={{ fontWeight: 600, marginBottom: 4 }}>Step 1: Approve this browser on an already-unlocked device</div>
              <div style={{ color: 'var(--muted)', marginBottom: 6 }}>
                Open <strong>Devices</strong> or <strong>Settings</strong> on your unlocked device, verify this safety fingerprint, and click{' '}
                <strong>Approve &amp; Send Encrypted Packet</strong>.
              </div>
              {vault.identity && (
                <div>
                  Safety Fingerprint: <code>{vault.identity.fingerprint}</code>
                </div>
              )}
            </div>
            <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
              <Button variant="primary" size="sm" disabled={busy} onClick={() => vault.refreshVault()}>
                <RefreshCw size={14} />
                Check for Approved Packet
              </Button>
              {vault.hasMasterLock && (
                <Button variant="ghost" size="sm" onClick={() => setShowEmergency((v) => !v)}>
                  Use Long Master Password / Emergency Secret
                </Button>
              )}
            </div>
          </div>
        )}

        {/* State 3: Shared Packet Received — Require Long Master Password */}
        {(vault.status === 'awaiting_master_password' || vault.status === 'locked') && (
          <form onSubmit={handleUnlockPacket} style={{ display: 'flex', flexDirection: 'column', gap: 10, maxWidth: 520 }}>
            <div style={{ padding: 10, borderRadius: 8, background: 'var(--surface-2)', fontSize: 'var(--text-xs)' }}>
              <strong>Shared RSA-2048 Encrypted Packet Ready</strong> — Your device received the encrypted <code>ARK + VRK</code> packet.
              Enter your <strong>Long Master Password</strong> to decrypt it with RSA-2048 and save your keys locally in encrypted format.
            </div>
            <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
              <input
                type="password"
                className="c-input"
                required
                placeholder="Enter your Long Master Password"
                value={masterPw}
                onChange={(e) => setMasterPw(e.target.value)}
                style={{ flex: 1, minWidth: 220 }}
              />
              <Button type="submit" variant="primary" disabled={busy || !masterPw}>
                <Lock size={14} />
                {busy ? 'Decrypting...' : 'Open Packet & Save Locally'}
              </Button>
            </div>
          </form>
        )}

        {/* State 4: Revoked */}
        {vault.status === 'revoked' && (
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, color: 'var(--danger)', fontSize: 'var(--text-sm)' }}>
            <AlertTriangle size={16} />
            <span>This device key was revoked and its encrypted key packet has been wiped.</span>
          </div>
        )}

        {/* State 5: Unlocked Summary + Controls */}
        {vault.status === 'unlocked' && (
          <>
            <div
              style={{
                display: 'grid',
                gridTemplateColumns: 'repeat(auto-fit, minmax(150px, 1fr))',
                gap: 10,
                marginBottom: 12,
              }}
            >
              <div style={{ padding: 10, borderRadius: 8, border: '1px solid var(--border)' }}>
                <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Active Compartments</div>
                <div style={{ fontWeight: 700, fontSize: 'var(--text-base)' }}>{meta?.stats.activeVaults ?? activeVaults.length}</div>
              </div>
              <div style={{ padding: 10, borderRadius: 8, border: '1px solid var(--border)' }}>
                <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>V3 Encrypted Files</div>
                <div style={{ fontWeight: 700, fontSize: 'var(--text-base)' }}>{meta?.stats.v3EncryptedFiles ?? 0}</div>
              </div>
              <div style={{ padding: 10, borderRadius: 8, border: '1px solid var(--border)' }}>
                <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Legacy Files</div>
                <div style={{ fontWeight: 700, fontSize: 'var(--text-base)' }}>{meta?.stats.legacyFiles ?? 0}</div>
              </div>
              <div style={{ padding: 10, borderRadius: 8, border: '1px solid var(--border)' }}>
                <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Root Custody</div>
                <div style={{ fontWeight: 700, fontSize: 'var(--text-base)' }}>
                  {vault.hasMasterLock ? 'Master RSA-2048' : 'Device Sealed'}
                </div>
              </div>
            </div>

            {vault.lastRecoverySecret && (
              <div style={{ padding: 12, borderRadius: 8, background: 'var(--surface-2)', marginBottom: 12 }}>
                <div style={{ fontSize: 'var(--text-xs)', fontWeight: 600, marginBottom: 4 }}>
                  Emergency 256-bit Recovery Secret (shown once — keep offline in case all devices are lost):
                </div>
                <code style={{ wordBreak: 'break-all', fontSize: 'var(--text-xs)' }}>{vault.lastRecoverySecret}</code>
              </div>
            )}

            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
              <Button
                variant="ghost"
                size="sm"
                onClick={async () => {
                  await vault.lockVault();
                  showToast('Local keys cleared — enter Long Master Password to unlock again', 'info');
                }}
              >
                <Lock size={14} />
                Lock &amp; Clear Local Keys
              </Button>
              <input
                type="password"
                className="c-input"
                placeholder="Long Master Password to rotate ARK"
                value={rotatePwInput}
                onChange={(e) => setRotatePwInput(e.target.value)}
                style={{ flex: 1, minWidth: 220 }}
              />
              <Button variant="secondary" size="sm" disabled={busy || rotatePwInput.trim().length < 12} onClick={handleRotateArk}>
                Rotate ARK + Re-Wrap RSA-2048
              </Button>
            </div>
          </>
        )}
      </Card>

      {/* Compartment Vault Keys */}
      {vault.status === 'unlocked' && vault.hierarchyInitialized && (
        <Card style={{ padding: 20 }}>
          <h3 style={{ margin: '0 0 8px', fontSize: 'var(--text-base)', fontWeight: 600 }}>
            Compartment Vault Keys (Photos, Videos, Documents, Other)
          </h3>
          <p style={{ margin: '0 0 12px', fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
            Each category has an independent 256-bit key wrapped by your ARK.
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

      {/* Device Approval Queue */}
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
                    FP: <code>{d.fingerprint}</code> · ARK v{d.arkVersion} · <code>{d.keyWrapAlgorithm || 'rsa-oaep-2048+x25519'}</code>
                    {d.lastAuthorizedAt ? ` · Last active ${formatTime(d.lastAuthorizedAt)}` : ''}
                  </div>
                </div>
                <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                  <StatusPill tone={d.enrollmentStatus === 'enrolled' ? 'ok' : d.enrollmentStatus === 'revoked' ? 'danger' : 'warn'}>
                    {d.enrollmentStatus}
                  </StatusPill>
                  {vault.status === 'unlocked' &&
                    d.enrollmentStatus !== 'revoked' &&
                    (d.enrollmentStatus === 'pending_approval' || !d.hasEnvelope) &&
                    d.deviceId !== vault.identity?.deviceId && (
                      <Button
                        variant="primary"
                        size="sm"
                        disabled={busy}
                        onClick={async () => {
                          setBusy(true);
                          setErr('');
                          try {
                            await vault.approveEnrolledDevice(d);
                            showToast(`Sent RSA-2048 encrypted ARK+VRK packet to ${d.deviceName}`, 'ok');
                          } catch (ex) {
                            setErr(ex instanceof Error ? ex.message : 'Approve failed');
                          } finally {
                            setBusy(false);
                          }
                        }}
                      >
                        Approve &amp; Send Encrypted Packet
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
                          showToast(`Revoked device ${d.deviceName}`, 'info');
                        } catch (ex) {
                          setErr(ex instanceof Error ? ex.message : 'Revoke failed');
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

      {/* Emergency Recovery Section (only if user lost all devices or toggles fallback) */}
      {(vault.status !== 'uninitialized' && (showEmergency || vault.status === 'unlocked')) && (
        <Card style={{ padding: 20 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 10 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              <Lock size={17} />
              <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>
                Emergency 256-bit Recovery Secret Backup
              </h3>
            </div>
            <StatusPill tone={hasSecretBackup ? 'ok' : 'warn'}>
              {hasSecretBackup ? 'Backup Saved' : 'Missing'}
            </StatusPill>
          </div>
          {vault.status === 'unlocked' ? (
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
                } catch (ex) {
                  setErr(ex instanceof Error ? ex.message : 'Failed to regenerate secret');
                } finally {
                  setBusy(false);
                }
              }}
            >
              Regenerate 256-bit Emergency Recovery Secret
            </Button>
          ) : (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              {vault.hasMasterLock && (
                <form onSubmit={handleUnlockPacket} style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
                  <input
                    type="password"
                    className="c-input"
                    placeholder="Unlock directly with Long Master Password"
                    value={masterPw}
                    onChange={(e) => setMasterPw(e.target.value)}
                    style={{ flex: 1, minWidth: 220 }}
                  />
                  <Button type="submit" variant="secondary" size="sm" disabled={busy || !masterPw}>
                    Unlock with Master Password
                  </Button>
                </form>
              )}
              <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
                <input
                  type="password"
                  className="c-input"
                  placeholder="Emergency 256-bit Recovery Secret"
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
                      showToast('ARK restored via Emergency Recovery Secret', 'ok');
                    } catch (ex) {
                      setErr(ex instanceof Error ? ex.message : 'Invalid recovery secret');
                    } finally {
                      setBusy(false);
                    }
                  }}
                >
                  Restore via Secret
                </Button>
              </div>
            </div>
          )}
        </Card>
      )}

      {/* Security Events */}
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
