import React, { useEffect, useState } from 'react';
import { Send, Smartphone, Trash2, UploadCloud } from 'lucide-react';
import { formatBytes } from '../../../api/client';
import { Button } from '../../../components/Button';
import { Card, StatusPill } from '../../../components/Card';
import {
  clearDropTokenState,
  consumeWebOAuthHashIfPresent,
  fetchCloudoraDriveAccounts,
  getDropTokenState,
  mintCloudoraDriveToken,
} from '../drive/dropDriveClient';
import {
  DropConnectedGoogleAccount,
  DropDeviceRecord,
  DropSettingsState,
  DropTransferManifest,
} from '../models/dropTypes';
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
  const [connectedAccounts, setConnectedAccounts] = useState<DropConnectedGoogleAccount[]>([]);
  const [loadingAccounts, setLoadingAccounts] = useState(false);
  const [status, setStatus] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  const loadConnectedAccounts = async () => {
    setLoadingAccounts(true);
    try {
      const list = await fetchCloudoraDriveAccounts();
      setConnectedAccounts(list);
      if (list.length > 0 && !settings.selectedAccountId) {
        const preferred = list.find((a) => a.enabled) || list[0];
        updateSettings({ selectedAccountId: preferred.id, connectedEmail: preferred.email });
      }
    } catch {
      // Ignore if backend is unreachable
    } finally {
      setLoadingAccounts(false);
    }
  };

  useEffect(() => {
    consumeWebOAuthHashIfPresent().then((tok) => {
      if (tok) {
        setIsAuthed(true);
        setAuthedEmail(tok.email);
      }
    });
    loadConnectedAccounts();
  }, []);

  useEffect(() => {
    if (isAuthed) {
      syncDropDevicesWeb()
        .then((list) => {
          setDevices(list);
          if (!selectedRecipient && list.length > 0) setSelectedRecipient(list[0]);
        })
        .catch(() => {});
    }
  }, [isAuthed]);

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
      const manifest = await sendDropFilesWeb(
        selectedFiles,
        selectedRecipient,
        settings.dailyLimitBytes,
        (msg) => setStatus(msg),
        settings.selectedAccountId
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
                    Select &amp; authorize one of your previously connected Google accounts in Cloudora Drop Settings first.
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

          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <span style={{ fontWeight: 600, fontSize: 'var(--text-xs)' }}>
              Previously Connected Google Accounts (Cloudora)
            </span>
            <Button size="sm" variant="secondary" disabled={loadingAccounts} onClick={loadConnectedAccounts}>
              {loadingAccounts ? 'Refreshing...' : 'Refresh List'}
            </Button>
          </div>

          {connectedAccounts.length === 0 ? (
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              No previously connected Google Drive accounts found in Cloudora. Connect an account in Cloud Services → Google Drive Pool first.
            </div>
          ) : (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              {connectedAccounts.map((acc) => {
                const isSelected =
                  settings.selectedAccountId === acc.id ||
                  (!!settings.connectedEmail && settings.connectedEmail.toLowerCase() === acc.email.toLowerCase());
                const isSessionMatch =
                  isAuthed && (!authedEmail || authedEmail.toLowerCase() === acc.email.toLowerCase());
                return (
                  <Card
                    key={acc.id}
                    variant="compact"
                    interactive
                    onClick={async () => {
                      setError('');
                      updateSettings({ selectedAccountId: acc.id, connectedEmail: acc.email });
                      try {
                        setBusy(true);
                        const tok = await mintCloudoraDriveToken(acc.id);
                        setIsAuthed(true);
                        setAuthedEmail(tok.email || acc.email);
                        setStatus(`Activated Cloudora Drive account: ${tok.email || acc.email}`);
                      } catch (err) {
                        setError(err instanceof Error ? err.message : 'Failed to activate Drive account');
                      } finally {
                        setBusy(false);
                      }
                    }}
                    style={{
                      cursor: 'pointer',
                      border: isSelected ? '1px solid var(--accent)' : undefined,
                      display: 'flex',
                      justifyContent: 'space-between',
                      alignItems: 'center',
                      gap: 10,
                    }}
                  >
                    <div>
                      <div style={{ fontWeight: 600, fontSize: 'var(--text-xs)' }}>
                        {acc.email || acc.label || acc.id}
                      </div>
                      <div style={{ fontSize: 11, color: 'var(--muted)' }}>
                        {acc.label ? `${acc.label} · ` : ''}
                        {acc.status} · Free {formatBytes(acc.freeUsableBytes || 0)}
                      </div>
                    </div>
                    <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                      {isSessionMatch && isSelected ? (
                        <StatusPill tone="ok">Active</StatusPill>
                      ) : isSelected ? (
                        <StatusPill tone="muted">Selected</StatusPill>
                      ) : (
                        <Button
                          size="sm"
                          variant="secondary"
                          disabled={busy}
                          onClick={async (e) => {
                            e.stopPropagation();
                            setError('');
                            updateSettings({ selectedAccountId: acc.id, connectedEmail: acc.email });
                            try {
                              setBusy(true);
                              const tok = await mintCloudoraDriveToken(acc.id);
                              setIsAuthed(true);
                              setAuthedEmail(tok.email || acc.email);
                              setStatus(`Activated Cloudora Drive account: ${tok.email || acc.email}`);
                            } catch (err) {
                              setError(err instanceof Error ? err.message : 'Failed to activate Drive account');
                            } finally {
                              setBusy(false);
                            }
                          }}
                        >
                          Use
                        </Button>
                      )}
                    </div>
                  </Card>
                );
              })}
            </div>
          )}

          {(() => {
            const selectedAccount =
              connectedAccounts.find((a) => a.id === settings.selectedAccountId) ||
              connectedAccounts.find(
                (a) => !!settings.connectedEmail && a.email.toLowerCase() === settings.connectedEmail.toLowerCase()
              ) ||
              null;
            const targetEmail = selectedAccount?.email || settings.connectedEmail || '';
            const sessionMatchesSelected =
              isAuthed && (!targetEmail || !authedEmail || authedEmail.toLowerCase() === targetEmail.toLowerCase());

            if (!selectedAccount) return null;

            return (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
                  {sessionMatchesSelected ? (
                    <>
                      <StatusPill tone="ok">Authorized for Drop: {authedEmail || targetEmail}</StatusPill>
                      <Button
                        size="sm"
                        variant="danger"
                        onClick={() => {
                          clearDropTokenState();
                          setIsAuthed(false);
                          setAuthedEmail('');
                        }}
                      >
                        Clear Session
                      </Button>
                    </>
                  ) : (
                    <Button
                      size="sm"
                      variant="primary"
                      disabled={busy}
                      onClick={async () => {
                        setError('');
                        try {
                          setBusy(true);
                          const tok = await mintCloudoraDriveToken(selectedAccount.id);
                          setIsAuthed(true);
                          setAuthedEmail(tok.email || targetEmail);
                          setStatus(`Activated Cloudora Drive account: ${tok.email || targetEmail}`);
                        } catch (err) {
                          setError(err instanceof Error ? err.message : 'Failed to activate Drive account');
                        } finally {
                          setBusy(false);
                        }
                      }}
                    >
                      <UploadCloud size={14} /> Use {targetEmail}
                    </Button>
                  )}
                </div>
              </div>
            );
          })()}

          <div style={{ fontSize: 11, color: 'var(--muted)' }}>
            Only your previously connected Cloudora Google accounts are shown here. Uses your existing Drive free space (auto-freed after delivery).
          </div>
        </Card>
      )}
    </div>
  );
};
