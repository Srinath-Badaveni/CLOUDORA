import React, { useEffect, useState } from 'react';
import { KeyRound, LogOut, Palette, Shield, ShieldCheck } from 'lucide-react';
import { apiFetch, formatTime } from '../api/client';
import { BottomSheet } from '../components/BottomSheet';
import { Button } from '../components/Button';
import { Card, StatusPill } from '../components/Card';
import { SegmentedControl } from '../components/Chip';
import { SecurityDashboard } from '../components/SecurityDashboard';
import { useToast } from '../components/Toast';
import { useVault } from '../crypto/vaultContext';
import { applyThemeMode, getInitialThemeMode, ThemeMode } from '../tokens';
import { User } from '../types';

interface Props {
  user: User;
  onLogout: () => void;
  themeMode?: ThemeMode;
  onChangeTheme?: (mode: ThemeMode) => void;
}

interface AuditEntry {
  id: string;
  event_type: string;
  ip_address: string | null;
  created_at: string;
}

export const SettingsPage: React.FC<Props> = ({ user, onLogout, themeMode, onChangeTheme }) => {
  const [totpEnabled, setTotpEnabled] = useState(Boolean(user.totpEnabled));
  const [setupSecret, setSetupSecret] = useState<string | null>(null);
  const [setupUri, setSetupUri] = useState<string | null>(null);
  const [code, setCode] = useState('');
  const [disablePass, setDisablePass] = useState('');
  const [msg, setMsg] = useState('');
  const [err, setErr] = useState('');
  const [logs, setLogs] = useState<AuditEntry[]>([]);
  const [confirmLogoutAll, setConfirmLogoutAll] = useState(false);
  const [localTheme, setLocalTheme] = useState<ThemeMode>(() => themeMode ?? getInitialThemeMode());
  const { showToast } = useToast();
  const vault = useVault();
  const [recoveryInput, setRecoveryInput] = useState('');
  const [vaultBusy, setVaultBusy] = useState(false);
  const [vaultErr, setVaultErr] = useState('');
  const [createdPhrase, setCreatedPhrase] = useState<string | null>(null);

  const activeTheme = themeMode ?? localTheme;

  const setTheme = (next: ThemeMode) => {
    setLocalTheme(next);
    applyThemeMode(next);
    onChangeTheme?.(next);
  };

  useEffect(() => {
    apiFetch<{ logs: AuditEntry[] }>('/api/auth/audit-logs')
      .then((d) => setLogs(d.logs))
      .catch(() => {});
  }, []);

  const start2faSetup = async () => {
    setErr('');
    setMsg('');
    const d = await apiFetch<{ secret: string; otpauthUri: string }>('/api/auth/2fa/setup', { method: 'POST' });
    setSetupSecret(d.secret);
    setSetupUri(d.otpauthUri);
  };

  const verify2fa = async (e: React.FormEvent) => {
    e.preventDefault();
    setErr('');
    try {
      await apiFetch('/api/auth/2fa/verify', {
        method: 'POST',
        body: JSON.stringify({ code }),
      });
      setTotpEnabled(true);
      setSetupSecret(null);
      setSetupUri(null);
      setCode('');
      setMsg('Two-factor authentication is now enabled.');
      showToast('2FA enabled', 'ok');
    } catch (error) {
      setErr(error instanceof Error ? error.message : 'Verification failed');
    }
  };

  const disable2fa = async (e: React.FormEvent) => {
    e.preventDefault();
    setErr('');
    try {
      await apiFetch('/api/auth/2fa/disable', {
        method: 'POST',
        body: JSON.stringify({ password: disablePass, code }),
      });
      setTotpEnabled(false);
      setDisablePass('');
      setCode('');
      setMsg('Two-factor authentication disabled.');
      showToast('2FA disabled', 'info');
    } catch (error) {
      setErr(error instanceof Error ? error.message : 'Failed to disable 2FA');
    }
  };

  const logoutAll = async () => {
    setConfirmLogoutAll(false);
    await apiFetch('/api/auth/logout-all', { method: 'POST' });
    onLogout();
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      <Card>
        <div style={{ display: 'flex', flexWrap: 'wrap', justifyContent: 'space-between', alignItems: 'center', gap: 12 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
            <Palette size={18} strokeWidth={1.75} color="var(--accent)" />
            <div>
              <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>Appearance</h3>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                Ink Violet + Aurora theme follows system setting or your override
              </div>
            </div>
          </div>
          <SegmentedControl
            ariaLabel="Theme preference"
            value={activeTheme}
            onChange={setTheme}
            options={[
              { value: 'system', label: 'System' },
              { value: 'dark', label: 'Dark' },
              { value: 'light', label: 'Light' },
            ]}
          />
        </div>
      </Card>

      <Card>
        <h3 style={{ marginTop: 0, marginBottom: 8, fontSize: 'var(--text-base)', fontWeight: 600 }}>
          Account &amp; Active Sessions
        </h3>
        <p style={{ fontSize: 'var(--text-sm)', marginTop: 0, marginBottom: 14 }}>
          Signed in as <strong>{user.displayName}</strong> ({user.email}) · Role <code>{user.role}</code>
        </p>
        <div style={{ display: 'flex', gap: 10, flexWrap: 'wrap' }}>
          <Button variant="secondary" onClick={onLogout}>
            <LogOut size={15} strokeWidth={1.75} />
            Sign Out This Browser
          </Button>
          <Button variant="danger" onClick={() => setConfirmLogoutAll(true)}>
            Sign Out All Sessions
          </Button>
        </div>
      </Card>

      <Card>
        <div style={{ display: 'flex', alignItems: 'center', gap: 10, marginBottom: 10, flexWrap: 'wrap' }}>
          {totpEnabled ? (
            <ShieldCheck size={20} strokeWidth={1.75} color="var(--ok)" />
          ) : (
            <Shield size={20} strokeWidth={1.75} color="var(--accent)" />
          )}
          <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>Two-Factor Authentication (2FA)</h3>
          <StatusPill tone={totpEnabled ? 'ok' : 'warn'}>{totpEnabled ? 'Enabled' : 'Disabled'}</StatusPill>
        </div>

        {msg && <p style={{ color: 'var(--ok)', fontSize: 'var(--text-xs)' }}>{msg}</p>}
        {err && <p style={{ color: 'var(--danger)', fontSize: 'var(--text-xs)' }}>{err}</p>}

        {!totpEnabled && !setupSecret && (
          <div>
            <p style={{ color: 'var(--muted)', fontSize: 'var(--text-sm)', marginTop: 0 }}>
              Protect your account with Google Authenticator, 2FAS, or Authy.
            </p>
            <Button variant="primary" onClick={start2faSetup}>
              Enable 2FA Authenticator
            </Button>
          </div>
        )}

        {!totpEnabled && setupSecret && (
          <form onSubmit={verify2fa} style={{ display: 'flex', flexDirection: 'column', gap: 10, maxWidth: 420 }}>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              Add this setup key to your Authenticator app:
            </div>
            <code
              style={{
                padding: 12,
                background: 'var(--surface-2)',
                border: '1px solid var(--border)',
                borderRadius: 'var(--radius-control)',
                fontSize: 'var(--text-sm)',
                wordBreak: 'break-all',
              }}
            >
              {setupSecret}
            </code>
            {setupUri && (
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', wordBreak: 'break-all' }}>
                URI: {setupUri}
              </div>
            )}
            <input
              type="text"
              inputMode="numeric"
              className="c-input tabular-nums"
              required
              placeholder="Enter 6-digit code from app"
              value={code}
              onChange={(e) => setCode(e.target.value)}
            />
            <Button type="submit" variant="primary">Verify &amp; Activate 2FA</Button>
          </form>
        )}

        {totpEnabled && (
          <form onSubmit={disable2fa} style={{ display: 'flex', flexDirection: 'column', gap: 10, maxWidth: 360 }}>
            <input
              type="password"
              className="c-input"
              required
              placeholder="Current password"
              value={disablePass}
              onChange={(e) => setDisablePass(e.target.value)}
            />
            <input
              type="text"
              inputMode="numeric"
              className="c-input tabular-nums"
              required
              placeholder="6-digit 2FA code"
              value={code}
              onChange={(e) => setCode(e.target.value)}
            />
            <Button type="submit" variant="danger">Disable 2FA</Button>
          </form>
        )}
      </Card>

      <Card style={{ padding: 20 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 12 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
            <KeyRound size={18} />
            <div>
              <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>Encryption Keys &amp; Vault</h3>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                Save and manage your E2EE Vault Root Key (v{vault.keyVersion}) in Settings.
              </div>
            </div>
          </div>
          <StatusPill tone={vault.status === 'unlocked' ? 'ok' : 'warn'}>
            {vault.status === 'unlocked' ? 'Unlocked' : vault.status === 'uninitialized' ? 'Not Setup' : 'Locked'}
          </StatusPill>
        </div>

        {createdPhrase && (
          <div style={{ padding: 12, borderRadius: 8, background: 'var(--surface-2)', marginBottom: 12 }}>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginBottom: 4 }}>
              Save this Recovery Key safely (needed to unlock other devices):
            </div>
            <code style={{ wordBreak: 'break-all', fontSize: 'var(--text-sm)' }}>{createdPhrase}</code>
          </div>
        )}

        {vaultErr && (
          <p style={{ color: 'var(--danger)', fontSize: 'var(--text-sm)', margin: '0 0 10px' }}>{vaultErr}</p>
        )}

        {vault.status === 'unlocked' ? (
          <div style={{ display: 'flex', gap: 10, flexWrap: 'wrap' }}>
            <Button
              variant="ghost"
              onClick={async () => {
                await vault.lockVault();
                showToast('Vault locked and key cleared from browser', 'ok');
              }}
            >
              Lock &amp; Clear Saved Key
            </Button>
          </div>
        ) : vault.status === 'uninitialized' ? (
          <Button
            variant="primary"
            disabled={vaultBusy}
            onClick={async () => {
              setVaultBusy(true);
              setVaultErr('');
              try {
                const phrase = await vault.initializeVault();
                setCreatedPhrase(phrase);
                showToast('E2EE Vault created & key saved', 'ok');
              } catch (e) {
                setVaultErr(e instanceof Error ? e.message : 'Failed to create vault');
              } finally {
                setVaultBusy(false);
              }
            }}
          >
            {vaultBusy ? 'Creating Keys...' : 'Create E2EE Vault & Save Key'}
          </Button>
        ) : (
          <form
            onSubmit={async (e) => {
              e.preventDefault();
              setVaultBusy(true);
              setVaultErr('');
              try {
                await vault.unlockWithRecovery(recoveryInput);
                setRecoveryInput('');
                showToast('Vault unlocked & key saved', 'ok');
              } catch (err) {
                setVaultErr(err instanceof Error ? err.message : 'Invalid recovery key');
              } finally {
                setVaultBusy(false);
              }
            }}
            style={{ display: 'flex', gap: 10, maxWidth: 460, flexWrap: 'wrap' }}
          >
            <input
              type="password"
              className="c-input"
              required
              placeholder="Paste Recovery Key / Passphrase"
              value={recoveryInput}
              onChange={(e) => setRecoveryInput(e.target.value)}
              style={{ flex: 1, minWidth: 220 }}
            />
            <Button type="submit" variant="primary" disabled={vaultBusy}>
              {vaultBusy ? 'Unlocking...' : 'Unlock & Save Key'}
            </Button>
          </form>
        )}
      </Card>

      <SecurityDashboard />

      <Card style={{ padding: logs.length === 0 ? 20 : 0, overflowX: 'auto' }}>
        <div style={{ padding: logs.length === 0 ? 0 : '18px 20px 12px' }}>
          <h3 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>Recent Security Audit Log</h3>
        </div>
        {logs.length === 0 ? (
          <p style={{ color: 'var(--muted)', fontSize: 'var(--text-sm)', margin: '8px 0 0' }}>
            No audit events recorded yet.
          </p>
        ) : (
          <table className="c-table">
            <thead>
              <tr>
                <th>Event</th>
                <th>IP</th>
                <th>Time</th>
              </tr>
            </thead>
            <tbody>
              {logs.map((l) => (
                <tr key={l.id}>
                  <td><code>{l.event_type}</code></td>
                  <td style={{ color: 'var(--muted)' }}>{l.ip_address || '—'}</td>
                  <td className="tabular-nums" style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>
                    {formatTime(l.created_at)}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </Card>

      <BottomSheet
        open={confirmLogoutAll}
        onClose={() => setConfirmLogoutAll(false)}
        maxWidth={440}
        title="Sign Out All Sessions?"
      >
        <p style={{ margin: '0 0 16px', color: 'var(--muted)', fontSize: 'var(--text-sm)' }}>
          This will immediately sign out all browsers and Android clients connected to your account.
        </p>
        <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 10 }}>
          <Button variant="ghost" onClick={() => setConfirmLogoutAll(false)}>Cancel</Button>
          <Button variant="danger" onClick={logoutAll}>Sign Out All</Button>
        </div>
      </BottomSheet>
    </div>
  );
};
