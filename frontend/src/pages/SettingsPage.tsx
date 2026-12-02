import React, { useEffect, useState } from 'react';
import { Shield, ShieldCheck, LogOut } from 'lucide-react';
import { apiFetch, formatTime } from '../api/client';
import { User } from '../types';

interface Props {
  user: User;
  onLogout: () => void;
}

interface AuditEntry {
  id: string;
  event_type: string;
  ip_address: string | null;
  created_at: string;
}

export const SettingsPage: React.FC<Props> = ({ user, onLogout }) => {
  const [totpEnabled, setTotpEnabled] = useState(Boolean(user.totpEnabled));
  const [setupSecret, setSetupSecret] = useState<string | null>(null);
  const [setupUri, setSetupUri] = useState<string | null>(null);
  const [code, setCode] = useState('');
  const [disablePass, setDisablePass] = useState('');
  const [msg, setMsg] = useState('');
  const [err, setErr] = useState('');
  const [logs, setLogs] = useState<AuditEntry[]>([]);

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
    } catch (error) {
      setErr(error instanceof Error ? error.message : 'Failed to disable 2FA');
    }
  };

  const logoutAll = async () => {
    if (!confirm('Sign out of ALL browsers and devices?')) return;
    await apiFetch('/api/auth/logout-all', { method: 'POST' });
    onLogout();
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      <div className="card">
        <h3 style={{ marginTop: 0 }}>Account &amp; Active Sessions</h3>
        <p style={{ fontSize: '0.9rem' }}>
          Signed in as <strong>{user.displayName}</strong> ({user.email}) — Role: <code>{user.role}</code>
        </p>
        <div style={{ display: 'flex', gap: 10, flexWrap: 'wrap' }}>
          <button className="btn-secondary" onClick={onLogout}>
            <LogOut size={14} style={{ verticalAlign: 'middle', marginRight: 6 }} />
            Sign Out This Browser
          </button>
          <button className="btn-danger" onClick={logoutAll}>
            Sign Out All Sessions
          </button>
        </div>
      </div>

      <div className="card">
        <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 8 }}>
          {totpEnabled ? <ShieldCheck size={20} color="#059669" /> : <Shield size={20} color="#2563eb" />}
          <h3 style={{ margin: 0 }}>Two-Factor Authentication (2FA)</h3>
          <span className={`badge ${totpEnabled ? 'badge-ok' : 'badge-warn'}`}>
            {totpEnabled ? 'Enabled' : 'Disabled'}
          </span>
        </div>

        {msg && <p style={{ color: 'var(--ok)', fontSize: '0.85rem' }}>{msg}</p>}
        {err && <p style={{ color: 'var(--danger)', fontSize: '0.85rem' }}>{err}</p>}

        {!totpEnabled && !setupSecret && (
          <div>
            <p style={{ color: 'var(--muted)', fontSize: '0.86rem' }}>
              Protect your account with Google Authenticator, 2FAS, or Authy.
            </p>
            <button className="btn-primary" onClick={start2faSetup}>
              Enable 2FA Authenticator
            </button>
          </div>
        )}

        {!totpEnabled && setupSecret && (
          <form onSubmit={verify2fa} style={{ display: 'flex', flexDirection: 'column', gap: 10, maxWidth: 420 }}>
            <div style={{ fontSize: '0.84rem', color: 'var(--muted)' }}>
              Add this setup key to your Authenticator app:
            </div>
            <code style={{ padding: 10, background: 'var(--surface-2)', borderRadius: 8, fontSize: '0.9rem', wordBreak: 'break-all' }}>
              {setupSecret}
            </code>
            {setupUri && (
              <div style={{ fontSize: '0.75rem', color: 'var(--muted)', wordBreak: 'break-all' }}>
                URI: {setupUri}
              </div>
            )}
            <input
              type="text"
              inputMode="numeric"
              required
              placeholder="Enter 6-digit code from app"
              value={code}
              onChange={(e) => setCode(e.target.value)}
            />
            <button type="submit" className="btn-primary">Verify &amp; Activate 2FA</button>
          </form>
        )}

        {totpEnabled && (
          <form onSubmit={disable2fa} style={{ display: 'flex', flexDirection: 'column', gap: 10, maxWidth: 360 }}>
            <input
              type="password"
              required
              placeholder="Current password"
              value={disablePass}
              onChange={(e) => setDisablePass(e.target.value)}
            />
            <input
              type="text"
              inputMode="numeric"
              required
              placeholder="6-digit 2FA code"
              value={code}
              onChange={(e) => setCode(e.target.value)}
            />
            <button type="submit" className="btn-danger">Disable 2FA</button>
          </form>
        )}
      </div>

      <div className="card">
        <h3 style={{ marginTop: 0 }}>Recent Security Audit Log</h3>
        {logs.length === 0 ? (
          <p style={{ color: 'var(--muted)', fontSize: '0.85rem' }}>No audit events recorded yet.</p>
        ) : (
          <div style={{ overflowX: 'auto' }}>
            <table className="table">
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
                    <td style={{ color: 'var(--muted)' }}>{formatTime(l.created_at)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>
    </div>
  );
};
