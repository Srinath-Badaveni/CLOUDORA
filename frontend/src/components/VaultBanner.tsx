import React, { useState } from 'react';
import { Check, Copy, KeyRound, Lock, ShieldAlert, ShieldCheck } from 'lucide-react';
import { Button } from './Button';
import { Card } from './Card';
import { useVault } from '../crypto/vaultContext';

export const VaultBanner: React.FC = () => {
  const {
    status,
    identity,
    initializeVault,
    unlockWithRecovery,
    refreshVault,
  } = useVault();

  const [recoveryInput, setRecoveryInput] = useState('');
  const [createdPhrase, setCreatedPhrase] = useState<string | null>(null);
  const [copied, setCopied] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  if (status === 'loading' || status === 'unlocked') {
    if (!createdPhrase) return null;
  }

  const handleInit = async () => {
    setBusy(true);
    setError('');
    try {
      const phrase = await initializeVault();
      setCreatedPhrase(phrase);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to initialize vault');
    } finally {
      setBusy(false);
    }
  };

  const handleUnlock = async (e: React.FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError('');
    try {
      await unlockWithRecovery(recoveryInput);
      setRecoveryInput('');
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Invalid recovery phrase');
    } finally {
      setBusy(false);
    }
  };

  if (createdPhrase) {
    return (
      <Card style={{ borderColor: 'var(--ok)', marginBottom: 16 }}>
        <div style={{ display: 'flex', alignItems: 'flex-start', gap: 12 }}>
          <ShieldCheck size={22} color="var(--ok)" style={{ flexShrink: 0, marginTop: 2 }} />
          <div style={{ flex: 1 }}>
            <h3 style={{ margin: '0 0 6px', fontSize: 'var(--text-base)' }}>
              Zero-Knowledge Vault Initialized — Save Your Recovery Key
            </h3>
            <p style={{ margin: '0 0 10px', fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              The server never sees your encryption keys. Store this recovery key offline in a password manager.
              Without it or a trusted device, encrypted files cannot be recovered.
            </p>
            <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap' }}>
              <code
                style={{
                  flex: 1,
                  padding: '10px 12px',
                  background: 'var(--surface-2)',
                  borderRadius: 8,
                  fontSize: 'var(--text-sm)',
                  letterSpacing: '0.04em',
                  wordBreak: 'break-all',
                }}
              >
                {createdPhrase}
              </code>
              <Button
                variant="secondary"
                onClick={async () => {
                  await navigator.clipboard.writeText(createdPhrase);
                  setCopied(true);
                  setTimeout(() => setCopied(false), 2000);
                }}
              >
                {copied ? <Check size={14} /> : <Copy size={14} />}
                {copied ? 'Copied' : 'Copy'}
              </Button>
              <Button variant="primary" onClick={() => setCreatedPhrase(null)}>
                I Saved It
              </Button>
            </div>
          </div>
        </div>
      </Card>
    );
  }

  return (
    <Card style={{ borderColor: status === 'revoked' ? 'var(--danger)' : 'var(--accent)', marginBottom: 16 }}>
      <div style={{ display: 'flex', alignItems: 'flex-start', gap: 12 }}>
        {status === 'revoked' ? (
          <ShieldAlert size={22} color="var(--danger)" style={{ flexShrink: 0, marginTop: 2 }} />
        ) : (
          <Lock size={22} color="var(--accent)" style={{ flexShrink: 0, marginTop: 2 }} />
        )}
        <div style={{ flex: 1 }}>
          {status === 'uninitialized' && (
            <>
              <h3 style={{ margin: '0 0 4px', fontSize: 'var(--text-base)' }}>
                Enable Zero-Knowledge End-to-End Encryption
              </h3>
              <p style={{ margin: '0 0 12px', fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                Generate your local Vault Root Key &amp; X25519/Ed25519 device identity. All files, names, and thumbnails
                will be encrypted on this device before leaving your browser.
              </p>
              <Button variant="primary" onClick={handleInit} disabled={busy}>
                <KeyRound size={15} />
                {busy ? 'Initializing...' : 'Initialize E2EE Vault'}
              </Button>
            </>
          )}

          {status === 'pending_approval' && (
            <>
              <h3 style={{ margin: '0 0 4px', fontSize: 'var(--text-base)' }}>
                Device Awaiting Trusted Approval
              </h3>
              <p style={{ margin: '0 0 8px', fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                Approve this browser from an already-trusted device in <strong>Devices</strong> by verifying its
                Safety Fingerprint, or unlock immediately with your Recovery Key:
              </p>
              {identity && (
                <div style={{ marginBottom: 10, fontSize: 'var(--text-xs)' }}>
                  Fingerprint: <code>{identity.fingerprint}</code>
                </div>
              )}
              <form onSubmit={handleUnlock} style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
                <input
                  type="password"
                  className="c-input"
                  placeholder="Enter Recovery Key to unlock..."
                  value={recoveryInput}
                  onChange={(e) => setRecoveryInput(e.target.value)}
                  style={{ flex: 1, minWidth: 220 }}
                />
                <Button type="submit" variant="primary" disabled={busy || !recoveryInput.trim()}>
                  Unlock
                </Button>
                <Button type="button" variant="secondary" onClick={refreshVault}>
                  Check Approval
                </Button>
              </form>
            </>
          )}

          {status === 'locked' && (
            <>
              <h3 style={{ margin: '0 0 4px', fontSize: 'var(--text-base)' }}>E2EE Vault Locked</h3>
              <p style={{ margin: '0 0 10px', fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                Enter your Recovery Key to unlock encrypted files on this device.
              </p>
              <form onSubmit={handleUnlock} style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
                <input
                  type="password"
                  className="c-input"
                  placeholder="Recovery Key..."
                  value={recoveryInput}
                  onChange={(e) => setRecoveryInput(e.target.value)}
                  style={{ flex: 1, minWidth: 220 }}
                />
                <Button type="submit" variant="primary" disabled={busy || !recoveryInput.trim()}>
                  Unlock Vault
                </Button>
              </form>
            </>
          )}

          {status === 'revoked' && (
            <>
              <h3 style={{ margin: '0 0 4px', fontSize: 'var(--text-base)', color: 'var(--danger)' }}>
                Device Key Revoked
              </h3>
              <p style={{ margin: 0, fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                This device&apos;s cryptographic key has been revoked and can no longer obtain file keys.
              </p>
            </>
          )}

          {error && <p style={{ color: 'var(--danger)', fontSize: 'var(--text-xs)', margin: '8px 0 0' }}>{error}</p>}
        </div>
      </div>
    </Card>
  );
};
