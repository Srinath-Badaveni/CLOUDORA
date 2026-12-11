import React, { useEffect, useRef, useState } from 'react';
import { Lock, Moon, ShieldCheck, Sun } from 'lucide-react';
import { apiFetch } from '../api/client';
import { Button, IconButton } from '../components/Button';
import { Card } from '../components/Card';
import { applyThemeMode, getInitialThemeMode, ThemeMode } from '../tokens';
import { User } from '../types';

interface Props {
  onAuthed: (user: User) => void;
}

export const AuthPage: React.FC<Props> = ({ onAuthed }) => {
  const [initialized, setInitialized] = useState<boolean | null>(null);
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [otpDigits, setOtpDigits] = useState<string[]>(['', '', '', '', '', '']);
  const [needs2fa, setNeeds2fa] = useState(false);
  const [displayName, setDisplayName] = useState('');
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  const [googleLoading, setGoogleLoading] = useState(false);
  const [themeMode, setThemeMode] = useState<ThemeMode>(() => getInitialThemeMode());
  const otpRefs = useRef<(HTMLInputElement | null)[]>([]);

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

  useEffect(() => {
    if (needs2fa) {
      window.setTimeout(() => otpRefs.current[0]?.focus(), 40);
    }
  }, [needs2fa]);

  const totpCode = otpDigits.join('');

  const handleOtpChange = (index: number, raw: string) => {
    const cleaned = raw.replace(/\D/g, '');
    if (!cleaned) {
      setOtpDigits((prev) => {
        const next = [...prev];
        next[index] = '';
        return next;
      });
      return;
    }
    if (cleaned.length > 1) {
      const chars = cleaned.slice(0, 6).split('');
      setOtpDigits((prev) => {
        const next = [...prev];
        for (let i = 0; i < 6; i += 1) {
          if (chars[i]) next[i] = chars[i];
        }
        return next;
      });
      const target = Math.min(5, chars.length);
      otpRefs.current[target]?.focus();
      return;
    }
    setOtpDigits((prev) => {
      const next = [...prev];
      next[index] = cleaned;
      return next;
    });
    if (index < 5) {
      otpRefs.current[index + 1]?.focus();
    }
  };

  const handleOtpKeyDown = (index: number, e: React.KeyboardEvent<HTMLInputElement>) => {
    if (e.key === 'Backspace' && !otpDigits[index] && index > 0) {
      otpRefs.current[index - 1]?.focus();
    }
  };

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

  const toggleTheme = () => {
    const next: ThemeMode = themeMode === 'dark' ? 'light' : 'dark';
    setThemeMode(next);
    applyThemeMode(next);
  };

  const handleGoogleSignIn = async () => {
    setError('');
    setGoogleLoading(true);
    try {
      const origin = window.location.origin;
      const hint = email.trim().includes('@') ? `&loginHint=${encodeURIComponent(email.trim())}` : '';
      const res = await apiFetch<{ authUrl: string }>(
        `/api/auth/google/url?origin=${encodeURIComponent(origin)}${hint}`
      );
      window.location.href = res.authUrl;
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Google Sign-In failed');
      setGoogleLoading(false);
    }
  };

  return (
    <div
      style={{
        minHeight: '100vh',
        display: 'flex',
        flexDirection: 'column',
        alignItems: 'center',
        justifyContent: 'center',
        padding: 20,
        background: 'transparent',
        position: 'relative',
      }}
    >
      <div style={{ position: 'absolute', top: 20, right: 20 }}>
        <IconButton aria-label="Toggle theme" onClick={toggleTheme} title="Switch theme">
          {themeMode === 'light' ? <Moon size={16} strokeWidth={1.75} /> : <Sun size={16} strokeWidth={1.75} />}
        </IconButton>
      </div>

      <Card style={{ maxWidth: 420, width: '100%', padding: 28 }}>
        <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'flex-start', gap: 10, marginBottom: 20 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 12 }}>
            <img src="/icons/logo.png" alt="Cloudora" width={36} height={36} style={{ borderRadius: 10 }} />
            <span
              style={{
                fontSize: 'var(--text-xl)',
                fontWeight: 600,
                letterSpacing: '-0.03em',
                background: 'var(--accent-grad)',
                WebkitBackgroundClip: 'text',
                backgroundClip: 'text',
                color: 'transparent',
              }}
            >
              Cloudora
            </span>
          </div>
          <p style={{ color: 'var(--muted)', margin: 0, fontSize: 'var(--text-sm)' }}>
            {initialized === false
              ? 'Create the owner account for your personal Redmi cloud.'
              : 'Sign in to access your Redmi 9 Power personal cloud.'}
          </p>
        </div>

        {error && (
          <div
            role="alert"
            style={{
              background: 'var(--danger-soft)',
              border: '1px solid rgba(251, 113, 133, 0.36)',
              color: 'var(--danger)',
              padding: '10px 14px',
              borderRadius: 'var(--radius-control)',
              marginBottom: 16,
              fontSize: 'var(--text-xs)',
            }}
          >
            {error}
          </div>
        )}

        <form onSubmit={handleSubmit} style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
          {initialized === false && (
            <label style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
              <span style={{ fontSize: 'var(--text-xs)', fontWeight: 500, color: 'var(--muted)' }}>
                Display Name
              </span>
              <input
                type="text"
                className="c-input"
                value={displayName}
                onChange={(e) => setDisplayName(e.target.value)}
                placeholder="Srinath"
              />
            </label>
          )}

          <label style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
            <span style={{ fontSize: 'var(--text-xs)', fontWeight: 500, color: 'var(--muted)' }}>
              Email
            </span>
            <input
              type="email"
              className="c-input"
              required
              autoComplete="email"
              value={email}
              onChange={(e) => setEmail(e.target.value)}
              placeholder="you@example.com"
            />
          </label>

          <label style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
            <span style={{ fontSize: 'var(--text-xs)', fontWeight: 500, color: 'var(--muted)' }}>
              Password {initialized === false ? '(min 10 chars)' : ''}
            </span>
            <input
              type="password"
              className="c-input"
              required
              autoComplete={initialized === false ? 'new-password' : 'current-password'}
              minLength={initialized === false ? 10 : 1}
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              placeholder="••••••••••"
            />
          </label>

          {needs2fa && initialized !== false && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6, fontSize: 'var(--text-xs)', fontWeight: 500, color: 'var(--accent-2)' }}>
                <ShieldCheck size={14} strokeWidth={1.75} />
                2FA Authenticator Code (6 digits)
              </span>
              <div style={{ display: 'grid', gridTemplateColumns: 'repeat(6, 1fr)', gap: 8 }}>
                {otpDigits.map((digit, idx) => (
                  <input
                    key={idx}
                    ref={(el) => { otpRefs.current[idx] = el; }}
                    type="text"
                    inputMode="numeric"
                    maxLength={6}
                    aria-label={`2FA digit ${idx + 1}`}
                    value={digit}
                    onChange={(e) => handleOtpChange(idx, e.target.value)}
                    onKeyDown={(e) => handleOtpKeyDown(idx, e)}
                    className="c-input tabular-nums"
                    style={{
                      textAlign: 'center',
                      fontSize: 'var(--text-base)',
                      fontWeight: 600,
                      padding: '10px 4px',
                    }}
                  />
                ))}
              </div>
            </div>
          )}

          <Button
            type="submit"
            variant="primary"
            size="lg"
            loading={loading}
            disabled={initialized === null || googleLoading || (needs2fa && totpCode.length < 6)}
            style={{ width: '100%', marginTop: 4 }}
          >
            <Lock size={16} strokeWidth={1.75} />
            {loading ? 'Please wait...' : initialized === false ? 'Create Owner Account' : 'Sign In'}
          </Button>

          <div style={{ display: 'flex', alignItems: 'center', gap: 10, margin: '4px 0' }}>
            <div style={{ flex: 1, height: 1, background: 'var(--border)' }} />
            <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>or</span>
            <div style={{ flex: 1, height: 1, background: 'var(--border)' }} />
          </div>

          <Button
            type="button"
            variant="secondary"
            size="lg"
            loading={googleLoading}
            disabled={initialized === null || loading}
            onClick={handleGoogleSignIn}
            style={{ width: '100%' }}
          >
            <svg width="16" height="16" viewBox="0 0 24 24" aria-hidden="true">
              <path
                fill="#4285F4"
                d="M23.745 12.27c0-.7-.06-1.4-.19-2.07H12v4.51h6.6c-.29 1.52-1.14 2.82-2.4 3.68v3.05h3.88c2.27-2.09 3.665-5.17 3.665-9.17Z"
              />
              <path
                fill="#34A853"
                d="M12 24c3.24 0 5.95-1.08 7.93-2.91l-3.88-3.05c-1.08.72-2.45 1.16-4.05 1.16-3.12 0-5.77-2.11-6.72-4.96H1.29v3.14C3.26 21.3 7.31 24 12 24Z"
              />
              <path
                fill="#FBBC05"
                d="M5.28 14.24c-.24-.72-.38-1.49-.38-2.24s.14-1.52.38-2.24V6.62H1.29C.47 8.24 0 10.06 0 12s.47 3.76 1.29 5.38l3.99-3.14Z"
              />
              <path
                fill="#EA4335"
                d="M12 4.75c1.77 0 3.35.61 4.6 1.8l3.42-3.42C17.95 1.19 15.24 0 12 0 7.31 0 3.26 2.7 1.29 6.62l3.99 3.14c.95-2.85 3.6-4.96 6.72-4.96Z"
              />
            </svg>
            <span>{googleLoading ? 'Opening Google...' : 'Sign in with Google'}</span>
          </Button>
        </form>
      </Card>
    </div>
  );
};
