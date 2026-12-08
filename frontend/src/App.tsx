import React, { Suspense, lazy, useCallback, useEffect, useState } from 'react';
import {
  ArrowUpDown, ChevronLeft, ChevronRight, Clock, Cloud, Download, FolderOpen, Home,
  LayoutDashboard, Lock, LogOut, Moon, RefreshCw, Search, Settings, Share2, ShieldCheck,
  Smartphone, Sun, Upload, User as UserIcon, Wifi, WifiOff,
} from 'lucide-react';
import { apiFetch } from './api/client';
import { Button, IconButton } from './components/Button';
import { Card, StatusPill } from './components/Card';
import { CommandPalette } from './components/CommandPalette';
import { Skeleton } from './components/Skeleton';
import { decryptMetadata } from './crypto/e2ee';
import { useVault, VaultProvider } from './crypto/vaultContext';
import { usePwa } from './hooks/usePwa';
import { AuthPage } from './pages/AuthPage';
import { ShareUnlockPage } from './pages/ShareUnlockPage';
import { applyThemeMode, getInitialThemeMode, ThemeMode } from './tokens';
import { Device, FileEntry, TransferRecord, User } from './types';

// Route-level code splitting
const DashboardPage = lazy(() => import('./pages/DashboardPage').then((m) => ({ default: m.DashboardPage })));
const FilesPage = lazy(() => import('./pages/FilesPage').then((m) => ({ default: m.FilesPage })));
const TransfersPage = lazy(() => import('./pages/TransfersPage').then((m) => ({ default: m.TransfersPage })));
const CloudServicesPage = lazy(() => import('./pages/CloudServicesPage').then((m) => ({ default: m.CloudServicesPage })));
const SharesPage = lazy(() => import('./pages/SharesPage').then((m) => ({ default: m.SharesPage })));
const DevicesPage = lazy(() => import('./pages/DevicesPage').then((m) => ({ default: m.DevicesPage })));
const SettingsPage = lazy(() => import('./pages/SettingsPage').then((m) => ({ default: m.SettingsPage })));

type Tab =
  | 'dashboard'
  | 'files'
  | 'internal'
  | 'microsd'
  | 'photos'
  | 'videos'
  | 'documents'
  | 'recent'
  | 'transfers'
  | 'cloud'
  | 'shares'
  | 'devices'
  | 'settings'
  | 'profile';

const TAB_TITLES: Record<Tab, string> = {
  dashboard: 'Overview',
  files: 'My Files',
  internal: 'Internal Storage',
  microsd: 'SD Card',
  photos: 'Photos',
  videos: 'Videos',
  documents: 'Documents',
  recent: 'Recent Files',
  transfers: 'Upload Manager',
  cloud: 'Cloud Services',
  shares: 'Shared Files',
  devices: 'Device Management',
  settings: 'Settings',
  profile: 'Account & Device',
};

const PageFallback: React.FC = () => (
  <Card>
    <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
      <Skeleton width="35%" height={20} />
      <Skeleton width="100%" height={80} />
      <Skeleton width="100%" height={140} />
    </div>
  </Card>
);

const CompactVaultNotice: React.FC<{ visible: boolean; onOpenSettings: () => void }> = ({ visible, onOpenSettings }) => {
  const { status } = useVault();
  if (!visible || status === 'unlocked' || status === 'loading') return null;
  const msg =
    status === 'uninitialized'
      ? 'E2EE Master Key is not set up yet. Create your Long Master Password in Settings.'
      : status === 'pending_approval'
      ? 'This browser is waiting for device approval. Approve it in Devices / Settings, then enter your Long Master Password.'
      : status === 'awaiting_master_password'
      ? 'Encrypted shared packet received! Enter your Long Master Password in Settings to open & save keys locally.'
      : status === 'revoked'
      ? 'This device key has been revoked.'
      : 'E2EE Vault is locked. Enter your Long Master Password in Settings.';
  return (
    <Card
      style={{
        padding: '10px 14px',
        marginBottom: 12,
        display: 'flex',
        justifyContent: 'space-between',
        alignItems: 'center',
        gap: 12,
      }}
    >
      <span style={{ fontSize: 'var(--text-sm)', color: 'var(--muted)' }}>{msg}</span>
      <Button variant="primary" size="sm" onClick={onOpenSettings}>
        Open Key Settings
      </Button>
    </Card>
  );
};

const E2eeStatusPill: React.FC = () => {
  const { status } = useVault();
  if (status === 'unlocked') {
    return (
      <StatusPill tone="ok">
        <ShieldCheck size={12} strokeWidth={1.75} />
        E2EE Active
      </StatusPill>
    );
  }
  return (
    <StatusPill tone={status === 'revoked' ? 'danger' : 'warn'}>
      <Lock size={12} strokeWidth={1.75} />
      {status === 'pending_approval'
        ? 'Pending Approval'
        : status === 'awaiting_master_password'
        ? 'Password Required'
        : status === 'revoked'
        ? 'Revoked'
        : 'Vault Locked'}
    </StatusPill>
  );
};

export const App: React.FC = () => {
  const hashRoute = window.location.hash || '';
  if (hashRoute.startsWith('#/share/')) {
    const raw = hashRoute.slice('#/share/'.length);
    const [tokenPart, fragPart] = raw.split('#k=');
    return <ShareUnlockPage token={decodeURIComponent(tokenPart || '')} fragmentSecret={fragPart || ''} />;
  }
  const [user, setUser] = useState<User | null>(null);
  const [checkingAuth, setCheckingAuth] = useState(true);
  const [tab, setTab] = useState<Tab>('dashboard');
  const [railCollapsed, setRailCollapsed] = useState(false);
  const [cmdOpen, setCmdOpen] = useState(false);
  const [avatarMenuOpen, setAvatarMenuOpen] = useState(false);
  const [themeMode, setThemeMode] = useState<ThemeMode>(() => getInitialThemeMode());
  const [pendingCmdAction, setPendingCmdAction] = useState<{ type: 'upload' | 'new-folder'; nonce: number } | null>(null);

  const [devices, setDevices] = useState<Device[]>([]);
  const [recentFiles, setRecentFiles] = useState<(FileEntry & { deviceName?: string })[]>([]);
  const [transfers, setTransfers] = useState<TransferRecord[]>([]);
  const [filesTarget, setFilesTarget] = useState<{ deviceId?: string; volume: 'internal' | 'microsd' }>({
    volume: 'internal',
  });
  const pwa = usePwa();

  const cycleTheme = useCallback(() => {
    setThemeMode((prev) => {
      const next: ThemeMode = prev === 'system' ? 'dark' : prev === 'dark' ? 'light' : 'system';
      applyThemeMode(next);
      return next;
    });
  }, []);

  const handleSetTheme = useCallback((next: ThemeMode) => {
    setThemeMode(next);
    applyThemeMode(next);
  }, []);

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        setCmdOpen((o) => !o);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, []);

  const loadData = useCallback(async () => {
    try {
      const [devRes, recRes, trRes] = await Promise.all([
        apiFetch<{ devices: Device[] }>('/api/devices'),
        apiFetch<{ files: (FileEntry & { deviceName?: string })[] }>('/api/files/recent'),
        apiFetch<{ transfers: TransferRecord[] }>('/api/transfers'),
      ]);
      setDevices(devRes.devices);
      setRecentFiles(recRes.files);
      setTransfers(trRes.transfers);
    } catch {
      // ignore if unauthenticated
    }
  }, []);

  useEffect(() => {
    apiFetch<{ user: User }>('/api/auth/me')
      .then((d) => setUser(d.user))
      .catch(() => setUser(null))
      .finally(() => setCheckingAuth(false));
  }, []);

  useEffect(() => {
    if (!user) return;
    loadData();

    const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    const ws = new WebSocket(`${proto}//${window.location.host}/ws/client`);
    ws.onmessage = (ev) => {
      try {
        const msg = JSON.parse(ev.data);
        if (
          msg.type === 'DEVICE_ONLINE' ||
          msg.type === 'DEVICE_OFFLINE' ||
          msg.type === 'STORAGE_STATUS_UPDATE' ||
          msg.type === 'UPLOAD_PROGRESS' ||
          msg.type === 'CATALOG_UPDATED'
        ) {
          loadData();
        }
      } catch {
        // ignore
      }
    };
    return () => ws.close();
  }, [user, loadData]);

  const handleLogout = async () => {
    setAvatarMenuOpen(false);
    await apiFetch('/api/auth/logout', { method: 'POST' });
    setUser(null);
  };

  if (checkingAuth) {
    return (
      <div style={{ minHeight: '100vh', display: 'flex', alignItems: 'center', justifyContent: 'center', padding: 24 }}>
        <Card style={{ width: '100%', maxWidth: 360 }}>
          <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
            <Skeleton width="45%" height={22} />
            <Skeleton width="100%" height={14} />
            <Skeleton width="80%" height={14} />
          </div>
        </Card>
      </div>
    );
  }

  if (!user) {
    return <AuthPage onAuthed={(u) => setUser(u)} />;
  }

  return (
    <VaultProvider userId={user.id}>
      <AppAuthed
        user={user}
        setUser={setUser}
        tab={tab}
        setTab={setTab}
        railCollapsed={railCollapsed}
        setRailCollapsed={setRailCollapsed}
        cmdOpen={cmdOpen}
        setCmdOpen={setCmdOpen}
        avatarMenuOpen={avatarMenuOpen}
        setAvatarMenuOpen={setAvatarMenuOpen}
        themeMode={themeMode}
        cycleTheme={cycleTheme}
        handleSetTheme={handleSetTheme}
        pendingCmdAction={pendingCmdAction}
        setPendingCmdAction={setPendingCmdAction}
        devices={devices}
        recentFiles={recentFiles}
        transfers={transfers}
        filesTarget={filesTarget}
        setFilesTarget={setFilesTarget}
        loadData={loadData}
        handleLogout={handleLogout}
        pwa={pwa}
      />
    </VaultProvider>
  );
};

interface AppAuthedProps {
  user: User;
  setUser: React.Dispatch<React.SetStateAction<User | null>>;
  tab: Tab;
  setTab: React.Dispatch<React.SetStateAction<Tab>>;
  railCollapsed: boolean;
  setRailCollapsed: React.Dispatch<React.SetStateAction<boolean>>;
  cmdOpen: boolean;
  setCmdOpen: React.Dispatch<React.SetStateAction<boolean>>;
  avatarMenuOpen: boolean;
  setAvatarMenuOpen: React.Dispatch<React.SetStateAction<boolean>>;
  themeMode: ThemeMode;
  cycleTheme: () => void;
  handleSetTheme: (next: ThemeMode) => void;
  pendingCmdAction: { type: 'upload' | 'new-folder'; nonce: number } | null;
  setPendingCmdAction: React.Dispatch<React.SetStateAction<{ type: 'upload' | 'new-folder'; nonce: number } | null>>;
  devices: Device[];
  recentFiles: (FileEntry & { deviceName?: string })[];
  transfers: TransferRecord[];
  filesTarget: { deviceId?: string; volume: 'internal' | 'microsd' };
  setFilesTarget: React.Dispatch<React.SetStateAction<{ deviceId?: string; volume: 'internal' | 'microsd' }>>;
  loadData: () => Promise<void>;
  handleLogout: () => Promise<void>;
  pwa: ReturnType<typeof usePwa>;
}

const AppAuthed: React.FC<AppAuthedProps> = ({
  user,
  tab,
  setTab,
  railCollapsed,
  setRailCollapsed,
  cmdOpen,
  setCmdOpen,
  avatarMenuOpen,
  setAvatarMenuOpen,
  themeMode,
  cycleTheme,
  handleSetTheme,
  pendingCmdAction,
  setPendingCmdAction,
  devices,
  recentFiles,
  transfers,
  filesTarget,
  setFilesTarget,
  loadData,
  handleLogout,
  pwa,
}) => {
  const { vrk } = useVault();
  const [resolvedRecentFiles, setResolvedRecentFiles] = useState<(FileEntry & { deviceName?: string })[]>(recentFiles);

  useEffect(() => {
    let cancelled = false;
    const resolveRecent = async () => {
      const next = await Promise.all(
        recentFiles.map(async (raw) => {
          if (
            vrk &&
            (raw.encryptionVersion === 'e2ee-v1' ||
              raw.encryptionVersion === 'e2ee-v2' ||
              raw.encryptionVersion === 'e2ee-v3') &&
            raw.encryptedMeta &&
            raw.entryId
          ) {
            try {
              const meta = await decryptMetadata(vrk, raw.encryptedMeta, raw.entryId);
              return {
                ...raw,
                name: meta.name,
                relativePath: meta.relativePath,
                mimeCategory: meta.mimeCategory,
                size: meta.size,
                modifiedAt: meta.modifiedAt || raw.modifiedAt,
              };
            } catch {
              return raw;
            }
          }
          return raw;
        })
      );
      if (!cancelled) setResolvedRecentFiles(next);
    };
    resolveRecent();
    return () => {
      cancelled = true;
    };
  }, [recentFiles, vrk]);

  const navItems: { id: Tab; label: string; icon: React.ReactNode }[] = [
    { id: 'dashboard', label: 'Overview', icon: <LayoutDashboard size={18} strokeWidth={1.75} /> },
    { id: 'files', label: 'My Files', icon: <FolderOpen size={18} strokeWidth={1.75} /> },
    { id: 'recent', label: 'Recent', icon: <Clock size={18} strokeWidth={1.75} /> },
    { id: 'transfers', label: 'Uploads', icon: <ArrowUpDown size={18} strokeWidth={1.75} /> },
    { id: 'cloud', label: 'Cloud Services', icon: <Cloud size={18} strokeWidth={1.75} /> },
    { id: 'shares', label: 'Shared', icon: <Share2 size={18} strokeWidth={1.75} /> },
    { id: 'devices', label: 'Devices', icon: <Smartphone size={18} strokeWidth={1.75} /> },
    { id: 'settings', label: 'Settings', icon: <Settings size={18} strokeWidth={1.75} /> },
  ];

  const primaryDevice = devices.find((d) => d.status !== 'revoked') || devices[0];
  const themeLabel = themeMode === 'system' ? 'System' : themeMode === 'light' ? 'Light' : 'Dark';

  return (
    <div className="c-shell">
      {/* Collapsible Icon Rail Sidebar */}
      <aside className={`c-rail ${railCollapsed ? 'is-collapsed' : ''}`} aria-label="Primary navigation">
        <div className="c-rail__brand">
          <div className="c-rail__logo">
            <img src="/icons/logo.png" alt="Cloudora" width={28} height={28} style={{ borderRadius: 8 }} />
            {!railCollapsed && <span className="c-rail__wordmark">Cloudora</span>}
          </div>
          {!railCollapsed && (
            <IconButton
              variant="ghost"
              aria-label="Collapse sidebar"
              onClick={() => setRailCollapsed(true)}
              style={{ width: 32, height: 32 }}
            >
              <ChevronLeft size={16} strokeWidth={1.75} />
            </IconButton>
          )}
        </div>

        {railCollapsed && (
          <IconButton
            variant="ghost"
            aria-label="Expand sidebar"
            onClick={() => setRailCollapsed(false)}
            style={{ width: 40, height: 40, marginBottom: 6 }}
          >
            <ChevronRight size={16} strokeWidth={1.75} />
          </IconButton>
        )}

        {navItems.map((item) => (
          <button
            key={item.id}
            type="button"
            title={railCollapsed ? item.label : undefined}
            aria-label={item.label}
            aria-current={tab === item.id ? 'page' : undefined}
            className={`c-rail__item ${tab === item.id ? 'is-active' : ''}`}
            onClick={() => setTab(item.id)}
          >
            {item.icon}
            {!railCollapsed && <span>{item.label}</span>}
          </button>
        ))}

        <div style={{ flex: 1 }} />

        {pwa.canInstall && (
          <Button
            variant="primary"
            size="sm"
            onClick={pwa.promptInstall}
            style={{ width: railCollapsed ? 42 : '100%', paddingInline: railCollapsed ? 0 : 12, marginBottom: 6 }}
            title="Install App"
          >
            <Download size={15} strokeWidth={1.75} />
            {!railCollapsed && <span>Install App</span>}
          </Button>
        )}

        <button
          type="button"
          title={railCollapsed ? `Theme: ${themeLabel}` : undefined}
          aria-label={`Theme: ${themeLabel}`}
          className="c-rail__item"
          onClick={cycleTheme}
        >
          {themeMode === 'light' ? <Sun size={18} strokeWidth={1.75} /> : <Moon size={18} strokeWidth={1.75} />}
          {!railCollapsed && <span>Theme: {themeLabel}</span>}
        </button>

        <button
          type="button"
          title={railCollapsed ? 'Sign Out' : undefined}
          aria-label="Sign Out"
          className="c-rail__item"
          onClick={handleLogout}
        >
          <LogOut size={18} strokeWidth={1.75} />
          {!railCollapsed && <span>Sign Out</span>}
        </button>
      </aside>

      <div className="c-main-wrap">
        {/* Desktop Top Bar */}
        <header className="c-topbar">
          <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
            <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Cloudora</span>
            <span style={{ color: 'var(--muted)' }}>/</span>
            <h1 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>{TAB_TITLES[tab]}</h1>
          </div>

          <button
            type="button"
            className="c-cmd-trigger"
            onClick={() => setCmdOpen(true)}
            aria-label="Open global search and command palette"
          >
            <span style={{ display: 'inline-flex', alignItems: 'center', gap: 8 }}>
              <Search size={14} strokeWidth={1.75} />
              <span>Search files or jump...</span>
            </span>
            <span className="c-kbd">Ctrl K</span>
          </button>

          <div style={{ display: 'flex', alignItems: 'center', gap: 10, position: 'relative' }}>
            <Button
              variant="primary"
              size="sm"
              disabled={!primaryDevice || primaryDevice.status !== 'online'}
              onClick={() => {
                setTab('files');
                setPendingCmdAction({ type: 'upload', nonce: Date.now() });
              }}
            >
              <Upload size={14} strokeWidth={1.75} />
              Upload
            </Button>

            <IconButton
              aria-label={`Theme: ${themeLabel}`}
              title={`Theme: ${themeLabel}`}
              onClick={cycleTheme}
              style={{ width: 36, height: 36 }}
            >
              {themeMode === 'light' ? <Sun size={16} strokeWidth={1.75} /> : <Moon size={16} strokeWidth={1.75} />}
            </IconButton>

            <E2eeStatusPill />

            {primaryDevice && (
              <StatusPill tone={primaryDevice.status === 'online' ? 'ok' : 'danger'} dot>
                {primaryDevice.status === 'online' ? <Wifi size={12} strokeWidth={1.75} /> : <WifiOff size={12} strokeWidth={1.75} />}
                {primaryDevice.deviceName} · {primaryDevice.status}
              </StatusPill>
            )}

            <button
              type="button"
              onClick={() => setAvatarMenuOpen((o) => !o)}
              aria-expanded={avatarMenuOpen}
              aria-label="Account menu"
              style={{
                display: 'inline-flex',
                alignItems: 'center',
                gap: 8,
                padding: '4px 10px 4px 4px',
                borderRadius: 'var(--radius-pill)',
                border: '1px solid var(--border)',
                background: 'var(--surface-2)',
                color: 'var(--text)',
                cursor: 'pointer',
                fontFamily: 'inherit',
                fontSize: 'var(--text-xs)',
                fontWeight: 600,
              }}
            >
              <span
                style={{
                  width: 28,
                  height: 28,
                  borderRadius: 'var(--radius-pill)',
                  background: 'var(--accent-grad)',
                  color: 'var(--on-accent)',
                  display: 'inline-flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                  fontSize: 12,
                }}
              >
                {(user.displayName || user.email || 'U').charAt(0).toUpperCase()}
              </span>
              <span>{user.displayName}</span>
            </button>

            {avatarMenuOpen && (
              <Card
                variant="compact"
                elevated
                style={{
                  position: 'absolute',
                  right: 0,
                  top: 'calc(100% + 8px)',
                  width: 210,
                  zIndex: 40,
                  display: 'flex',
                  flexDirection: 'column',
                  gap: 6,
                }}
              >
                <div style={{ padding: '4px 8px', fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                  {user.email}
                </div>
                <Button variant="ghost" size="sm" onClick={() => { setTab('settings'); setAvatarMenuOpen(false); }} style={{ justifyContent: 'flex-start' }}>
                  <Settings size={14} strokeWidth={1.75} />
                  Settings
                </Button>
                <Button variant="ghost" size="sm" onClick={cycleTheme} style={{ justifyContent: 'flex-start' }}>
                  {themeMode === 'light' ? <Sun size={14} strokeWidth={1.75} /> : <Moon size={14} strokeWidth={1.75} />}
                  Theme: {themeLabel}
                </Button>
                <Button variant="danger" size="sm" onClick={handleLogout} style={{ justifyContent: 'flex-start' }}>
                  <LogOut size={14} strokeWidth={1.75} />
                  Sign Out
                </Button>
              </Card>
            )}
          </div>
        </header>

        {/* Mobile Top Bar */}
        <header className="c-mobile-topbar">
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontWeight: 600 }}>
            <img src="/icons/logo.png" alt="Cloudora" width={26} height={26} style={{ borderRadius: 7 }} />
            <span style={{ fontSize: 'var(--text-base)' }}>{TAB_TITLES[tab]}</span>
          </div>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <IconButton aria-label="Search" onClick={() => setCmdOpen(true)} style={{ width: 36, height: 36 }}>
              <Search size={16} strokeWidth={1.75} />
            </IconButton>
            <E2eeStatusPill />

            {primaryDevice && (
              <StatusPill tone={primaryDevice.status === 'online' ? 'ok' : 'danger'} dot>
                {primaryDevice.status}
              </StatusPill>
            )}
            {pwa.canInstall && (
              <Button variant="primary" size="sm" onClick={pwa.promptInstall}>
                Install
              </Button>
            )}
          </div>
        </header>

        <main className="c-main">
          {pwa.hasUpdate && (
            <Card
              variant="compact"
              style={{
                marginBottom: 16,
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
                gap: 12,
                borderColor: 'var(--accent)',
              }}
            >
              <span style={{ fontSize: 'var(--text-sm)' }}>A new version of Cloudora is ready.</span>
              <Button variant="primary" size="sm" onClick={pwa.applyUpdate}>
                <RefreshCw size={14} strokeWidth={1.75} />
                Reload
              </Button>
            </Card>
          )}

          <CompactVaultNotice visible={tab !== 'settings'} onOpenSettings={() => setTab('settings')} />

          <Suspense fallback={<PageFallback />}>
            <div key={tab} className="c-page-enter">
            {tab === 'dashboard' && (
              <DashboardPage
                userName={user.displayName || user.email}
                devices={devices}
                recentFiles={recentFiles}
                transfers={transfers}
                onRefreshDevice={async (id) => {
                  await apiFetch(`/api/devices/${id}/refresh-storage`, { method: 'POST' });
                  setTimeout(loadData, 500);
                }}
                onOpenVolume={(deviceId, volume) => {
                  setFilesTarget({ deviceId, volume });
                  setTab('files');
                }}
                onOpenCategory={(cat) => setTab(cat)}
                onUploadShortcut={() => {
                  setTab('files');
                  setPendingCmdAction({ type: 'upload', nonce: Date.now() });
                }}
                onGoDevices={() => setTab('devices')}
              />
            )}

            {tab === 'files' && (
              <FilesPage
                devices={devices}
                initialDeviceId={filesTarget.deviceId}
                initialVolume={filesTarget.volume}
                pendingCommandAction={pendingCmdAction}
              />
            )}

            {tab === 'internal' && <FilesPage devices={devices} initialVolume="internal" title="Internal Storage" pendingCommandAction={pendingCmdAction} />}
            {tab === 'microsd' && <FilesPage devices={devices} initialVolume="microsd" title="Portable microSD" pendingCommandAction={pendingCmdAction} />}
            {tab === 'photos' && <FilesPage devices={devices} categoryFilter="image" title="Photos" pendingCommandAction={pendingCmdAction} />}
            {tab === 'videos' && <FilesPage devices={devices} categoryFilter="video" title="Videos" pendingCommandAction={pendingCmdAction} />}
            {tab === 'documents' && <FilesPage devices={devices} categoryFilter="document" title="Documents" pendingCommandAction={pendingCmdAction} />}

            {tab === 'recent' && (
              <Card>
                <h3 style={{ marginTop: 0 }}>Recent Files</h3>
                {resolvedRecentFiles.length === 0 ? (
                  <p style={{ color: 'var(--muted)' }}>No cached recent files yet. Browse a folder in My Files first.</p>
                ) : (
                  resolvedRecentFiles.map((f, idx) => (
                    <div
                      key={`${f.volumeKey}:${f.entryId || f.relativePath || idx}`}
                      style={{
                        display: 'flex',
                        justifyContent: 'space-between',
                        padding: '10px 0',
                        borderBottom: '1px solid var(--border-subtle)',
                      }}
                    >
                      <span>{f.name || 'Encrypted file'}</span>
                      <span style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>{f.volumeKey}</span>
                    </div>
                  ))
                )}
              </Card>
            )}

            {tab === 'transfers' && <TransfersPage transfers={transfers} onReload={loadData} />}
            {tab === 'cloud' && <CloudServicesPage devices={devices} onReload={loadData} />}
            {tab === 'shares' && <SharesPage />}
            {tab === 'devices' && <DevicesPage devices={devices} onReload={loadData} />}
            {tab === 'settings' && (
              <SettingsPage user={user} onLogout={handleLogout} themeMode={themeMode} onChangeTheme={handleSetTheme} />
            )}

            {tab === 'profile' && (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
                <SettingsPage user={user} onLogout={handleLogout} themeMode={themeMode} onChangeTheme={handleSetTheme} />
                <DevicesPage devices={devices} onReload={loadData} />
              </div>
            )}
            </div>
          </Suspense>
        </main>
      </div>

      {/* Mobile Bottom Nav with Floating Pill Indicator */}
      <nav className="c-mobile-nav" aria-label="Mobile navigation">
        {[
          { id: 'dashboard' as Tab, label: 'Home', icon: <Home size={19} strokeWidth={1.75} /> },
          { id: 'files' as Tab, label: 'Files', icon: <FolderOpen size={19} strokeWidth={1.75} /> },
          { id: 'transfers' as Tab, label: 'Uploads', icon: <ArrowUpDown size={19} strokeWidth={1.75} /> },
          { id: 'cloud' as Tab, label: 'Cloud', icon: <Cloud size={19} strokeWidth={1.75} /> },
          { id: 'shares' as Tab, label: 'Shared', icon: <Share2 size={19} strokeWidth={1.75} /> },
          { id: 'profile' as Tab, label: 'Profile', icon: <UserIcon size={19} strokeWidth={1.75} /> },
        ].map((item) => {
          const active = tab === item.id;
          return (
            <button
              key={item.id}
              type="button"
              aria-current={active ? 'page' : undefined}
              className={`c-mobile-nav__btn ${active ? 'is-active' : ''}`}
              onClick={() => setTab(item.id)}
            >
              <span className="c-mobile-nav__pill">{item.icon}</span>
              <span>{item.label}</span>
            </button>
          );
        })}
      </nav>

      <CommandPalette
        open={cmdOpen}
        onClose={() => setCmdOpen(false)}
        recentFiles={resolvedRecentFiles}
        onNavigateTab={(next) => setTab(next)}
        onTriggerUpload={() => {
          setTab('files');
          setPendingCmdAction({ type: 'upload', nonce: Date.now() });
        }}
        onTriggerNewFolder={() => {
          setTab('files');
          setPendingCmdAction({ type: 'new-folder', nonce: Date.now() });
        }}
        onOpenRecentFile={(f) => {
          setFilesTarget({ deviceId: primaryDevice?.id, volume: f.volumeKey });
          setTab('files');
        }}
        onCycleTheme={cycleTheme}
        themeLabel={themeLabel}
      />
    </div>
  );
};
