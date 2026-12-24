import React, { useEffect, useState } from 'react';
import { Send, Smartphone, Trash2, UploadCloud } from 'lucide-react';
import { formatBytes } from '../../../api/client';
import { Button } from '../../../components/Button';
import { Card, StatusPill } from '../../../components/Card';
import {
  clearDropTokenState,
  consumeWebOAuthHashIfPresent,
  getDropTokenState,
  startWebGoogleDriveAuth,
} from '../drive/dropDriveClient';
import { DropDeviceRecord, DropSettingsState, DropTransferManifest } from '../models/dropTypes';
import {
  loadDropWebHistory,
  loadDropWebSettings,
  saveDropWebSettings,
  sendDropFilesWeb,
  syncDropDevicesWeb,
} from '../services/dropService';

type DropTab = 'send' | 'history' | 'settings';

export const DropPage: React.FC = () => {
  const [subTab, setSubTab] = useState<DropTab>('send');
  const [settings, setSettings] = useState<DropSettingsState>(() => loadDropWebSettings());
  const [authedEmail, setAuthedEmail] = useState<string>(() => getDropTokenState()?.email || '');
  const [isAuthed, setIsAuthed] = useState<boolean>(() => Boolean(getDropTokenState()));
  const [devices, setDevices] = useState<DropDeviceRecord[]>([]);
  const [selectedRecipient, setSelectedRecipient] = useState<DropDeviceRecord | null>(null);
  const [selectedFiles, setSelectedFiles] = useState<File[]>([]);
  const [history, setHistory] = useState<DropTransferManifest[]>(() => loadDropWebHistory());
  const [status, setStatus] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    consumeWebOAuthHashIfPresent().then((tok) => {
      if (tok) {
        setIsAuthed(true);
        setAuthedEmail(tok.email);
      }
    });
  }, []);

  const updateSettings = (patch: Partial<DropSettingsState>) => {
    const next = { ...settings, ...patch };
    setSettings(next);
    saveDropWebSettings(next);
  };

  const handleSyncDevices = async () => {
    setBusy(true);
    setError('');
    try {
      const list = await syncDropDevicesWeb();
      setDevices(list);
      setStatus(`Synced ${list.length} approved Drop device(s)`);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Device sync failed');
    } finally {
      setBusy(false);
    }
  };

  const handleSend = async () => {
    if (!selectedRecipient || selectedFiles.length === 0) return;
    setBusy(true);
    setError('');
    setStatus('');
    try {
      const manifest = await sendDropFilesWeb(selectedFiles, selectedRecipient, settings.dailyLimitBytes, (msg) =>
        setStatus(msg)
      );
      setHistory(loadDropWebHistory());
      setSelectedFiles([]);
      setStatus(`Sent ${manifest.files.length} encrypted file(s) to ${selectedRecipient.deviceName}`);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Send failed');
    } finally {
      setBusy(false);
    }
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      <Card variant="compact" style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 10 }}>
        <div>
          <div style={{ fontWeight: 700, fontSize: 'var(--text-base)' }}>Cloudora Drop</div>
          <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
            Encrypted WhatsApp-style photo &amp; video sharing via Google Drive (0 bytes through Render)
          </div>
        </div>
        <div style={{ display: 'flex', gap: 8 }}>
          <Button size="sm" variant={subTab === 'send' ? 'primary' : 'secondary'} onClick={() => setSubTab('send')}>
            Send Media
          </Button>
          <Button size="sm" variant={subTab === 'history' ? 'primary' : 'secondary'} onClick={() => setSubTab('history')}>
            History ({history.length})
          </Button>
          <Button size="sm" variant={subTab === 'settings' ? 'primary' : 'secondary'} onClick={() => setSubTab('settings')}>
            Settings
          </Button>
        </div>
      </Card>

      {status && <div style={{ fontSize: 'var(--text-xs)', color: 'var(--ok)' }}>{status}</div>}
      {error && <div style={{ fontSize: 'var(--text-xs)', color: 'var(--danger)' }}>{error}</div>}

      {subTab === 'send' && (
        <>
          {!settings.enabled ? (
            <Card variant="compact">
              <div style={{ fontWeight: 600, marginBottom: 8 }}>Cloudora Drop is Disabled</div>
              <Button variant="primary" size="sm" onClick={() => updateSettings({ enabled: true })}>
                Enable Cloudora Drop
              </Button>
            </Card>
          ) : (
            <>
              <Card variant="compact" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
                <div style={{ fontWeight: 600, fontSize: 'var(--text-sm)' }}>1. Select Photos &amp; Videos</div>
                <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
                  <input
                    type="file"
                    accept="image/*,video/*"
                    multiple
                    onChange={(e) => setSelectedFiles(Array.from(e.target.files || []))}
                  />
                  {selectedFiles.length > 0 && (
                    <Button size="sm" variant="secondary" onClick={() => setSelectedFiles([])}>
                      <Trash2 size={14} /> Clear ({selectedFiles.length} · {formatBytes(selectedFiles.reduce((a, f) => a + f.size, 0))})
                    </Button>
                  )}
                </div>
              </Card>

              <Card variant="compact" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
                <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                  <div style={{ fontWeight: 600, fontSize: 'var(--text-sm)' }}>2. Choose Recipient Device</div>
                  <Button size="sm" variant="secondary" disabled={!isAuthed || busy} onClick={handleSyncDevices}>
                    Sync Devices
                  </Button>
                </div>
                {!isAuthed ? (
                  <div style={{ fontSize: 'var(--text-xs)', color: 'var(--warn)' }}>
                    Connect Google Drive in Cloudora Drop Settings first.
                  </div>
                ) : devices.length === 0 ? (
                  <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                    No approved Drop devices synced yet. Click Sync Devices.
                  </div>
                ) : (
                  <div className="c-grid-2">
                    {devices.map((d) => {
                      const active = selectedRecipient?.deviceId === d.deviceId;
                      return (
                        <Card
                          key={d.deviceId}
                          variant="compact"
                          interactive
                          onClick={() => setSelectedRecipient(d)}
                          style={{
                            cursor: 'pointer',
                            border: active ? '1px solid var(--accent)' : undefined,
                            display: 'flex',
                            alignItems: 'center',
                            justifyContent: 'space-between',
                          }}
                        >
                          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                            <Smartphone size={16} />
                            <div>
                              <div style={{ fontWeight: 600, fontSize: 'var(--text-xs)' }}>{d.deviceName}</div>
                              <div style={{ fontSize: 11, color: 'var(--muted)' }}>{d.platform}</div>
                            </div>
                          </div>
                          {active && <StatusPill tone="ok">Selected</StatusPill>}
                        </Card>
                      );
                    })}
                  </div>
                )}
              </Card>

              <Button
                variant="primary"
                disabled={busy || !isAuthed || !selectedRecipient || selectedFiles.length === 0}
                onClick={handleSend}
              >
                <Send size={15} />
                <span>{busy ? 'Encrypting & Uploading...' : 'Encrypt & Send via Cloudora Drop'}</span>
              </Button>
            </>
          )}
        </>
      )}

      {subTab === 'history' && (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
          {history.length === 0 ? (
            <Card variant="compact">
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>No Cloudora Drop transfers yet.</div>
            </Card>
          ) : (
            history.map((m) => (
              <Card key={m.transferId} variant="compact" style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                <div>
                  <div style={{ fontWeight: 600, fontSize: 'var(--text-xs)' }}>
                    {m.files.length} file(s) · {formatBytes(m.totalSize)} → {m.receiverDeviceId}
                  </div>
                  <div style={{ fontSize: 11, color: 'var(--muted)' }}>{new Date(m.updatedAt).toLocaleString()}</div>
                </div>
                <StatusPill tone={m.uploadStatus === 'READY' || m.uploadStatus === 'COMPLETED' ? 'ok' : 'muted'}>
                  {m.uploadStatus}
                </StatusPill>
              </Card>
            ))
          )}
        </div>
      )}

      {subTab === 'settings' && (
        <Card variant="compact" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <span style={{ fontWeight: 600, fontSize: 'var(--text-sm)' }}>Enable Cloudora Drop</span>
            <input
              type="checkbox"
              checked={settings.enabled}
              onChange={(e) => updateSettings({ enabled: e.target.checked })}
            />
          </div>
          <label style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
            <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Dedicated Google OAuth Client ID</span>
            <input
              className="c-input"
              value={settings.oauthClientId}
              placeholder="...apps.googleusercontent.com"
              onChange={(e) => updateSettings({ oauthClientId: e.target.value })}
            />
          </label>
          <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
            {isAuthed ? (
              <>
                <StatusPill tone="ok">Connected: {authedEmail || 'Google Drive'}</StatusPill>
                <Button
                  size="sm"
                  variant="danger"
                  onClick={() => {
                    clearDropTokenState();
                    setIsAuthed(false);
                    setAuthedEmail('');
                  }}
                >
                  Disconnect
                </Button>
              </>
            ) : (
              <Button
                size="sm"
                variant="primary"
                onClick={() => {
                  try {
                    startWebGoogleDriveAuth(settings.oauthClientId);
                  } catch (err) {
                    setError(err instanceof Error ? err.message : 'OAuth error');
                  }
                }}
              >
                <UploadCloud size={14} /> Connect Google Drive
              </Button>
            )}
          </div>
          <div style={{ fontSize: 11, color: 'var(--muted)' }}>
            Security note: Browser tokens are stored ephemerally in sessionStorage only (unlike Android Keystore on mobile). Daily app allowance: 10 GB/day.
          </div>
        </Card>
      )}
    </div>
  );
};
