import React, { useEffect, useState } from 'react';
import { Download, Lock, ShieldCheck } from 'lucide-react';
import { formatBytes } from '../api/client';
import { Button } from '../components/Button';
import { Card } from '../components/Card';
import {
  aeadDecrypt,
  createDecryptStream,
  derivePassphraseKey,
  fromB64,
  getSodium,
  PLAIN_CHUNK_SIZE,
  SECRETSTREAM_ABYTES,
} from '../crypto/e2ee';

interface ShareInfo {
  token: string;
  kdfSalt: string | null;
  requiresPasscode: boolean;
  wrappedShareFek: string;
  encryptedShareMeta: string;
  downloadCount: number;
  maxDownloads: number;
  expiresAt: string;
}

export const ShareUnlockPage: React.FC<{ token: string; fragmentSecret?: string }> = ({
  token,
  fragmentSecret = '',
}) => {
  const [info, setInfo] = useState<ShareInfo | null>(null);
  const [passcode, setPasscode] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [statusMsg, setStatusMsg] = useState('');

  useEffect(() => {
    fetch(`/api/share/${encodeURIComponent(token)}/info`)
      .then(async (r) => {
        const d = await r.json();
        if (!r.ok) throw new Error(d.error || 'Share link unavailable');
        setInfo(d);
      })
      .catch((e) => setError(e instanceof Error ? e.message : 'Failed to load share'));
  }, [token]);

  const handleDownload = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!info) return;
    setBusy(true);
    setError('');
    setStatusMsg('Deriving decryption key locally...');

    try {
      const s = await getSodium();
      let shareKey: Uint8Array;
      if (info.requiresPasscode && info.kdfSalt) {
        const derived = await derivePassphraseKey(passcode.trim(), info.kdfSalt);
        shareKey = derived.key;
      } else if (fragmentSecret) {
        shareKey = fromB64(fragmentSecret);
      } else {
        throw new Error('Missing share decryption key or passcode');
      }

      // 1. Decrypt share metadata locally (server never saw filename or key)
      // Note: share-meta AD uses fileId; we probe or decrypt with stored meta
      const authToken = s.crypto_generichash(32, s.from_string('share-auth'), shareKey);
      const authVerifier = s.to_hex(s.crypto_generichash(32, authToken, null));

      setStatusMsg('Downloading encrypted ciphertext...');
      const resp = await fetch(`/api/share/${encodeURIComponent(token)}/ciphertext`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ authVerifier }),
      });

      if (!resp.ok) {
        const d = await resp.json().catch(() => ({}));
        throw new Error(d.error || `Download failed (${resp.status})`);
      }

      const fileId = resp.headers.get('X-Cloudora-File-Id') || '';
      const metaBytes = await aeadDecrypt(shareKey, info.encryptedShareMeta, `share-meta:${fileId}`);
      const meta = JSON.parse(s.to_string(metaBytes)) as {
        name: string;
        mimeCategory: string;
        size: number;
        streamHeaderB64: string;
        fileId: string;
        keyVersion: number;
      };

      setStatusMsg(`Decrypting & verifying ${meta.name}...`);
      const fek = await aeadDecrypt(
        shareKey,
        info.wrappedShareFek,
        `share-fek:${meta.fileId}:v${meta.keyVersion}`
      );
      const cipherBytes = new Uint8Array(await resp.arrayBuffer());
      const stream = await createDecryptStream(fek, meta.streamHeaderB64, meta.fileId, meta.keyVersion);

      const cipherChunkMax = PLAIN_CHUNK_SIZE + SECRETSTREAM_ABYTES;
      const plainParts: BlobPart[] = [];
      let offset = 0;
      let chunkIndex = 0;

      while (offset < cipherBytes.length) {
        const end = Math.min(cipherBytes.length, offset + cipherChunkMax);
        const slice = cipherBytes.subarray(offset, end);
        const { plaintext } = stream.decryptChunk(slice, chunkIndex);
        plainParts.push(new Uint8Array(plaintext));
        offset = end;
        chunkIndex++;
      }

      if (!stream.isFinalized()) {
        throw new Error('Ciphertext truncated: missing authenticated TAG_FINAL');
      }

      const blob = new Blob(plainParts, { type: 'application/octet-stream' });
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = meta.name;
      a.click();
      setTimeout(() => URL.revokeObjectURL(url), 10000);
      setStatusMsg(`Verified & decrypted ${meta.name} (${formatBytes(blob.size)})`);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Decryption failed');
      setStatusMsg('');
    } finally {
      setBusy(false);
    }
  };

  return (
    <div style={{ minHeight: '100vh', display: 'flex', alignItems: 'center', justifyContent: 'center', padding: 20 }}>
      <Card style={{ maxWidth: 440, width: '100%' }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 10, marginBottom: 10 }}>
          <ShieldCheck size={22} color="var(--ok)" />
          <h2 style={{ margin: 0, fontSize: 'var(--text-lg)' }}>Cloudora Zero-Knowledge Share</h2>
        </div>
        <p style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginTop: 0 }}>
          End-to-end encrypted with XChaCha20-Poly1305. Decryption happens strictly in your browser.
        </p>

        {error && <p style={{ color: 'var(--danger)', fontSize: 'var(--text-xs)' }}>{error}</p>}
        {statusMsg && <p style={{ color: 'var(--ok)', fontSize: 'var(--text-xs)' }}>{statusMsg}</p>}

        {info && (
          <form onSubmit={handleDownload} style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              Downloads: {info.downloadCount} / {info.maxDownloads}
            </div>
            {info.requiresPasscode && (
              <label style={{ display: 'flex', flexDirection: 'column', gap: 6, fontSize: 'var(--text-xs)' }}>
                <span>
                  <Lock size={12} style={{ verticalAlign: 'middle', marginRight: 4 }} />
                  Enter Share Passcode
                </span>
                <input
                  type="password"
                  className="c-input"
                  required
                  value={passcode}
                  onChange={(e) => setPasscode(e.target.value)}
                  placeholder="Passcode"
                />
              </label>
            )}
            <Button type="submit" variant="primary" disabled={busy}>
              <Download size={15} />
              {busy ? 'Decrypting...' : 'Decrypt & Download'}
            </Button>
          </form>
        )}
      </Card>
    </div>
  );
};
