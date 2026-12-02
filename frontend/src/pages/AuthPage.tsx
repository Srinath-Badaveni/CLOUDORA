import React, { useEffect, useState } from 'react';
import { Lock } from 'lucide-react';
import { apiFetch } from '../api/client';
import { User } from '../types';

interface Props {
  onAuthed: (user: User) => void;
}

export const AuthPage: React.FC<Props> = ({ onAuthed }) => {
  const [initialized, setInitialized] = useState<boolean | null>(null);
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [totpCode, setTotpCode] = useState('');
  const [needs2fa, setNeeds2fa] = useState(false);
  const [displayName, setDisplayName] = useState('');
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);

  useEffect(() => {
    apiFetch<{ initialized: boolean }>('/api/auth/setup-status')
      .then((d) => setInitialized(d.initialized))
      .catch((err) => {
        setError(
          err instanceof Error
            ? `Cannot reach Cloudora backend (${err.message}). Make sure the backend server is running and MONGODB_URI is configured.`
            : 'Cannot reach Cloudora backend.'
        );
        setInitialized(false);
      });
  }, []);

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setError('');
    setLoading(true);
    try {
      const endpoint = initialized === false ? '/api/auth/register' : '/api/auth/login';
      const payload =
        initialized === false
          ? { email, password, displayName }
          : { email, password, ...(needs2fa ? { totpCode } : {}) };
      const res = await fetch(endpoint, {
        method: 'POST',
        credentials: 'include',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      });
      const data = await res.json();
      if (!res.ok) {
        if (data?.requires2fa) {
          setNeeds2fa(true);
        }
        throw new Error(data?.error || 'Authentication failed');
      }
      onAuthed(data.user);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Authentication failed');
    } finally {
      setLoading(false);
    }
  };

  return (
    <div
      style={{
        minHeight: '100vh',
        display: 'flex',
        alignItems: 'center',
        justifyContent: 'center',
        padding: 20,
      }}
    >
      <div className="card" style={{ maxWidth: 420, width: '100%', padding: 28 }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 10, marginBottom: 8 }}>
          <img src="/icons/logo.png" alt="Cloudora" width={30} height={30} style={{ borderRadius: 8 }} />
          <h2 style={{ margin: 0 }}>Cloudora</h2>
        </div>
        <p style={{ color: 'var(--muted)', marginTop: 0, marginBottom: 20, fontSize: '0.9rem' }}>
          {initialized === false
            ? 'Create the owner account for your personal Redmi cloud.'
            : 'Sign in to access your Redmi 9 Power storage.'}
        </p>

        {error && (
          <div
            style={{
              background: 'rgba(239,68,68,0.15)',
              border: '1px solid rgba(239,68,68,0.4)',
              color: '#fca5a5',
              padding: '10px 12px',
              borderRadius: 8,
              marginBottom: 14,
              fontSize: '0.85rem',
            }}
          >
            {error}
          </div>
        )}

        <form onSubmit={handleSubmit} style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          {initialized === false && (
            <div>
              <label style={{ display: 'block', fontSize: '0.82rem', color: 'var(--muted)', marginBottom: 4 }}>
                Display Name
              </label>
              <input
                type="text"
                value={displayName}
                onChange={(e) => setDisplayName(e.target.value)}
                placeholder="Srinath"
                style={{ width: '100%' }}
              />
            </div>
          )}

          <div>
            <label style={{ display: 'block', fontSize: '0.82rem', color: 'var(--muted)', marginBottom: 4 }}>
              Email
            </label>
            <input
              type="email"
              required
              value={email}
              onChange={(e) => setEmail(e.target.value)}
              placeholder="you@example.com"
              style={{ width: '100%' }}
            />
          </div>

          <div>
            <label style={{ display: 'block', fontSize: '0.82rem', color: 'var(--muted)', marginBottom: 4 }}>
              Password {initialized === false ? '(min 10 chars)' : ''}
            </label>
            <input
              type="password"
              required
              minLength={initialized === false ? 10 : 1}
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              placeholder="••••••••••"
              style={{ width: '100%' }}
            />
          </div>

          {needs2fa && initialized !== false && (
            <div>
              <label style={{ display: 'block', fontSize: '0.82rem', color: 'var(--muted)', marginBottom: 4 }}>
                2FA Authenticator Code (6 digits)
              </label>
              <input
                type="text"
                inputMode="numeric"
                required
                value={totpCode}
                onChange={(e) => setTotpCode(e.target.value)}
                placeholder="123456"
                style={{ width: '100%' }}
              />
            </div>
          )}

          <button type="submit" className="btn-primary" disabled={loading || initialized === null} style={{ marginTop: 6 }}>
            <Lock size={14} style={{ verticalAlign: 'middle', marginRight: 6 }} />
            {loading ? 'Please wait...' : initialized === false ? 'Create Owner Account' : 'Sign In'}
          </button>
        </form>
      </div>
    </div>
  );
};
