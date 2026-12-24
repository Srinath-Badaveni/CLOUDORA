import React, { Suspense, lazy, useCallback, useEffect, useState } from 'react';
import {
  ArrowLeft, Bell, Clock, Download, Image, Layers, Library, Lock, LogOut, Moon, RefreshCw, Search, Settings, ShieldCheck,
  Sparkles, Sun, Upload, Wifi, WifiOff, X,
} from 'lucide-react';
import { apiFetch, createClientWebSocket } from './api/client';
import { Button, IconButton } from './components/Button';
import { Card, StatusPill } from './components/Card';
import { AddToAlbumModal } from './components/AddToAlbumModal';
import { CommandPalette } from './components/CommandPalette';
import { EmptyState } from './components/EmptyState';
import { PhotoViewerModal } from './components/PhotoViewerModal';
import { Skeleton } from './components/Skeleton';
import {
  createZeroKnowledgeShare,
  decryptMetadata,
  unwrapFekWithVaultKey,
  unwrapFileKey,
  zeroizeBytes,
} from './crypto/e2ee';
import { useVault, VaultProvider } from './crypto/vaultContext';
import { usePwa } from './hooks/usePwa';
import { AuthPage } from './pages/AuthPage';
import { ShareUnlockPage } from './pages/ShareUnlockPage';
import { applyThemeMode, getInitialThemeMode, ThemeMode } from './tokens';
import { Device, FileEntry, TransferRecord, User } from './types';

// Route-level code splitting
const DashboardPage = lazy(() => import('./pages/DashboardPage').then((m) => ({ default: m.DashboardPage })));
const FilesPage = lazy(() => import('./pages/FilesPage').then((m) => ({ default: m.FilesPage })));
const PhotosTimelinePage = lazy(() => import('./pages/PhotosTimelinePage').then((m) => ({ default: m.PhotosTimelinePage })));
const CollectionsPage = lazy(() => import('./pages/CollectionsPage').then((m) => ({ default: m.CollectionsPage })));
const MemoriesPage = lazy(() => import('./pages/MemoriesPage').then((m) => ({ default: m.MemoriesPage })));
const YearlyHighlightsPage = lazy(() => import('./pages/YearlyHighlightsPage').then((m) => ({ default: m.YearlyHighlightsPage })));
const IntelligencePage = lazy(() => import('./pages/IntelligencePage').then((m) => ({ default: m.IntelligencePage })));
const IntelligenceSettingsPage = lazy(() => import('./pages/IntelligenceSettingsPage').then((m) => ({ default: m.IntelligenceSettingsPage })));
const SearchPage = lazy(() => import('./pages/SearchPage').then((m) => ({ default: m.SearchPage })));
const LibraryPage = lazy(() => import('./pages/LibraryPage').then((m) => ({ default: m.LibraryPage })));
const TransfersPage = lazy(() => import('./pages/TransfersPage').then((m) => ({ default: m.TransfersPage })));
const CloudServicesPage = lazy(() => import('./pages/CloudServicesPage').then((m) => ({ default: m.CloudServicesPage })));
const SharesPage = lazy(() => import('./pages/SharesPage').then((m) => ({ default: m.SharesPage })));
const DevicesPage = lazy(() => import('./pages/DevicesPage').then((m) => ({ default: m.DevicesPage })));
const SettingsPage = lazy(() => import('./pages/SettingsPage').then((m) => ({ default: m.SettingsPage })));
const DropPage = lazy(() => import('./modules/cloudora-drop').then((m) => ({ default: m.DropPage })));

type Tab =
  | 'photos'
  | 'collections'
  | 'memories'
  | 'search'
  | 'library'
  | 'highlights'
  | 'dashboard'
  | 'files'
  | 'internal'
  | 'microsd'
  | 'videos'
  | 'documents'
  | 'recent'
  | 'transfers'
  | 'drop'
  | 'cloud'
  | 'shares'
  | 'devices'
  | 'settings'
  | 'profile'
  | 'intelligence'
  | 'intelligence_settings';

const TAB_TITLES: Record<Tab, string> = {
  photos: 'Photos',
  collections: 'Collections',
  memories: 'Memories',
  search: 'Search',
  library: 'Library',
  highlights: 'Yearly Highlights',
  dashboard: 'Overview',
  files: 'My Files',
  internal: 'Internal Storage',
  microsd: 'SD Card',
  videos: 'Videos',
  documents: 'Documents',
  recent: 'Recent Files',
  transfers: 'Upload Manager',
  drop: 'Cloudora Drop',
  cloud: 'Cloud Services',
  shares: 'Shared Files',
  devices: 'Device Management',
  settings: 'Settings',
  profile: 'Account & Device',
  intelligence: 'Personal Intelligence',
  intelligence_settings: 'Intelligence & Privacy',
};

const VALID_TABS = new Set<string>(Object.keys(TAB_TITLES));
function readTabFromUrl(): Tab {
  try {
    const raw = new URLSearchParams(window.location.search).get('tab');
    if (raw && VALID_TABS.has(raw)) return raw as Tab;
  } catch {
    // ignore
  }
  return 'photos';
}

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
  const [tab, setTabState] = useState<Tab>(() => readTabFromUrl());
  const [cmdOpen, setCmdOpen] = useState(false);
  const [avatarMenuOpen, setAvatarMenuOpen] = useState(false);
  const [online, setOnline] = useState<boolean>(() => (typeof navigator !== 'undefined' ? navigator.onLine : true));
  const [themeMode, setThemeMode] = useState<ThemeMode>(() => getInitialThemeMode());
  const [pendingCmdAction, setPendingCmdAction] = useState<{ type: 'upload' | 'new-folder'; nonce: number } | null>(null);

  const setTab = useCallback((next: Tab) => {
    setTabState(next);
    try {
      const url = new URL(window.location.href);
      url.searchParams.set('tab', next);
      window.history.pushState({ tab: next }, '', `${url.pathname}${url.search}${url.hash}`);
    } catch {
      // ignore history errors
    }
  }, []);

  useEffect(() => {
    const onPop = () => setTabState(readTabFromUrl());
    const onOnline = () => setOnline(true);
    const onOffline = () => setOnline(false);
    window.addEventListener('popstate', onPop);
    window.addEventListener('online', onOnline);
    window.addEventListener('offline', onOffline);
    return () => {
      window.removeEventListener('popstate', onPop);
      window.removeEventListener('online', onOnline);
      window.removeEventListener('offline', onOffline);
    };
  }, []);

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
        return;
      }
      if (e.altKey && !e.ctrlKey && !e.metaKey) {
        const map: Record<string, Tab> = {
          '1': 'photos',
          '2': 'collections',
          '3': 'memories',
          '4': 'search',
          '5': 'library',
        };
        const target = map[e.key];
        if (target) {
          e.preventDefault();
          setTab(target);
        }
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [setTab]);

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

    let active = true;
    let ws: WebSocket | null = null;
    void createClientWebSocket()
      .then((socket) => {
        if (!active) {
          socket.close();
          return;
        }
        ws = socket;
        ws.onmessage = (ev) => {
          try {
            const msg = JSON.parse(ev.data);
            if (
              msg.type === 'DEVICE_ONLINE' ||
              msg.type === 'DEVICE_OFFLINE' ||
              msg.type === 'STORAGE_STATUS_UPDATE' ||
              msg.type === 'UPLOAD_PROGRESS' ||
              msg.type === 'CATALOG_UPDATED' ||
              msg.type === 'INTELLIGENCE_NOTIFICATION'
            ) {
              loadData();
            }
          } catch {
            // ignore
          }
        };
      })
      .catch(() => {
        // API polling remains available when the live socket is unavailable.
      });
    return () => {
      active = false;
      ws?.close();
    };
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
        online={online}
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
  setTab: (next: Tab) => void;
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
  online: boolean;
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
  online,
  filesTarget,
  setFilesTarget,
  loadData,
  handleLogout,
  pwa,
}) => {
  const vault = useVault();
  const { vrk } = vault;
  const [resolvedRecentFiles, setResolvedRecentFiles] = useState<(FileEntry & { deviceName?: string })[]>(recentFiles);
  const [viewerState, setViewerState] = useState<{ entry: FileEntry; items: FileEntry[] } | null>(null);
  const [photosRefreshNonce, setPhotosRefreshNonce] = useState(0);
  const [albumPickerIds, setAlbumPickerIds] = useState<string[] | null>(null);
  const [shareStatusMsg, setShareStatusMsg] = useState<string | null>(null);
  const [dockSearchQuery, setDockSearchQuery] = useState('');

  const handleShareMediaEntry = useCallback(
    async (f: FileEntry) => {
      if (!vrk || !f.entryId || !f.wrappedFek) {
        setShareStatusMsg('Unlock your Vault in Settings to create zero-knowledge share links.');
        return;
      }
      try {
        const keyVer = f.keyVersion || 1;
        let fek: Uint8Array;
        if (f.vaultId && f.keyWrapNonce && vault.userId) {
          const vKey = vault.getVaultKeyById(f.vaultId, f.vaultKeyVersion || keyVer);
          if (vKey) {
            try {
              fek = await unwrapFekWithVaultKey({
                vaultKey: vKey,
                wrappedFileKey: f.wrappedFek,
                keyWrapNonce: f.keyWrapNonce,
                userId: vault.userId,
                vaultId: f.vaultId,
                fileId: f.entryId,
                keyVersion: f.vaultKeyVersion || keyVer,
                encryptionVersion: f.encryptionVersion || 'e2ee-v3',
              });
            } finally {
              zeroizeBytes(vKey);
            }
          } else {
            fek = await unwrapFileKey(vrk, f.wrappedFek, f.entryId, keyVer);
          }
        } else {
          fek = await unwrapFileKey(vrk, f.wrappedFek, f.entryId, keyVer);
        }
        const zk = await createZeroKnowledgeShare(
          fek,
          { name: f.name || 'Encrypted file', mimeCategory: f.mimeCategory || 'image', size: f.size },
          f.streamHeader || '',
          f.entryId,
          keyVer
        );
        zeroizeBytes(fek);
        const res = await apiFetch<{ token: string }>('/api/files/share', {
          method: 'POST',
          body: JSON.stringify({
            deviceId: f.deviceId || devices[0]?.id || '',
            volumeKey: f.volumeKey,
            fileId: f.entryId,
            wrappedShareFek: zk.wrappedShareFek,
            encryptedShareMeta: zk.encryptedShareMeta,
            kdfSalt: zk.kdfSalt,
            authVerifier: zk.authVerifier,
            expiresInHours: 24,
          }),
        });
        const frag = zk.shareSecretB64 ? `#k=${zk.shareSecretB64}` : '';
        const url = `${window.location.origin}/#/share/${res.token}${frag}`;
        if (navigator.clipboard) {
          await navigator.clipboard.writeText(url);
        }
        setShareStatusMsg(`Share link copied: ${url}`);
      } catch (err) {
        setShareStatusMsg(err instanceof Error ? err.message : 'Failed to create share link');
      }
    },
    [vrk, vault, devices]
  );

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
    { id: 'photos', label: 'Photos', icon: <Image size={19} strokeWidth={1.8} /> },
    { id: 'collections', label: 'Collections', icon: <Layers size={19} strokeWidth={1.8} /> },
    { id: 'memories', label: 'Memories', icon: <Clock size={19} strokeWidth={1.8} /> },
    { id: 'search', label: 'Search', icon: <Search size={19} strokeWidth={1.8} /> },
    { id: 'library', label: 'Library', icon: <Library size={19} strokeWidth={1.8} /> },
  ];

  const isLibrarySubRoute = (
    ['files', 'internal', 'microsd', 'videos', 'documents', 'recent', 'transfers', 'drop', 'cloud', 'shares', 'devices', 'settings', 'dashboard', 'highlights', 'profile', 'intelligence', 'intelligence_settings'] as Tab[]
  ).includes(tab);

  const primaryDevice = devices.find((d) => d.status !== 'revoked') || devices[0];
  const themeLabel = themeMode === 'system' ? 'System' : themeMode === 'light' ? 'Light' : 'Dark';

  return (
    <div className="c-shell">
      <div className="c-main-wrap">
        {/* Desktop Top Bar (no search bar; search lives in the floating bottom dock) */}
        <header className="c-topbar">
          <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
            {isLibrarySubRoute ? (
              <Button
                variant="ghost"
                size="sm"
                onClick={() => setTab('library')}
                style={{ paddingInline: 8, minHeight: 32 }}
              >
                <ArrowLeft size={15} strokeWidth={1.75} />
                Library
              </Button>
            ) : (
              <button
                type="button"
                onClick={() => setTab('photos')}
                style={{
                  display: 'inline-flex',
                  alignItems: 'center',
                  gap: 8,
                  border: 'none',
                  background: 'transparent',
                  color: 'var(--text)',
                  padding: 0,
                  cursor: 'pointer',
                  fontFamily: 'inherit',
                  fontWeight: 700,
                  fontSize: 'var(--text-sm)',
                }}
              >
                <img src="/icons/logo.png" alt="Cloudora" width={26} height={26} style={{ borderRadius: 7 }} />
                <span>Cloudora</span>
              </button>
            )}
            <span style={{ color: 'var(--muted)' }}>/</span>
            <h1 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 600 }}>{TAB_TITLES[tab]}</h1>
          </div>

          <div style={{ display: 'flex', alignItems: 'center', gap: 10, position: 'relative' }}>
            {pwa.canInstall && (
              <Button variant="secondary" size="sm" onClick={pwa.promptInstall}>
                <Download size={14} strokeWidth={1.75} />
                Install App
              </Button>
            )}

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

            <Button
              variant="ghost"
              size="sm"
              onClick={() => setTab('intelligence')}
              title="Personal Intelligence, Daily Briefing & Storage Guardian"
              style={{ minHeight: 34, paddingInline: 10 }}
            >
              <Sparkles size={15} strokeWidth={1.75} />
              <span>Intelligence</span>
            </Button>

            {!online && (
              <StatusPill tone="warn" dot>
                Offline
              </StatusPill>
            )}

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
            {isLibrarySubRoute ? (
              <IconButton
                variant="ghost"
                aria-label="Back to Library"
                onClick={() => setTab('library')}
                style={{ width: 32, height: 32 }}
              >
                <ArrowLeft size={16} strokeWidth={1.75} />
              </IconButton>
            ) : (
              <img src="/icons/logo.png" alt="Cloudora" width={26} height={26} style={{ borderRadius: 7 }} />
            )}
            <span style={{ fontSize: 'var(--text-base)' }}>{TAB_TITLES[tab]}</span>
          </div>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Button
              variant="ghost"
              size="sm"
              onClick={() => setTab('intelligence')}
              title="Personal Intelligence, Daily Briefing & Storage Guardian"
              style={{ minHeight: 34, paddingInline: 10 }}
            >
              <Sparkles size={15} strokeWidth={1.75} />
              <span>Intelligence</span>
            </Button>

            {!online && (
              <StatusPill tone="warn" dot>
                Offline
              </StatusPill>
            )}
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

        <div className="c-scroll-viewport">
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
            {tab === 'photos' && (
              <PhotosTimelinePage
                refreshNonce={photosRefreshNonce}
                onOpenViewer={(entry, list) => setViewerState({ entry, items: list })}
                onAddToAlbum={(ids) => setAlbumPickerIds(ids)}
                onShareEntry={handleShareMediaEntry}
                onUploadClick={() => {
                  setTab('files');
                  setPendingCmdAction({ type: 'upload', nonce: Date.now() });
                }}
              />
            )}
            {tab === 'collections' && (
              <CollectionsPage
                refreshNonce={photosRefreshNonce}
                onOpenViewer={(entry, list) => setViewerState({ entry, items: list })}
                onAddToAlbum={(ids) => setAlbumPickerIds(ids)}
                onShareEntry={handleShareMediaEntry}
              />
            )}
            {tab === 'memories' && (
              <MemoriesPage
                onOpenViewer={(entry, list) => setViewerState({ entry, items: list })}
                onOpenHighlights={() => setTab('highlights')}
                onShareEntry={handleShareMediaEntry}
              />
            )}
            {tab === 'search' && (
              <SearchPage
                externalQuery={dockSearchQuery}
                onExternalQueryChange={setDockSearchQuery}
                onOpenViewer={(entry, list) => setViewerState({ entry, items: list })}
              />
            )}
            {tab === 'library' && (
              <LibraryPage
                devices={devices}
                transfers={transfers}
                online={online}
                onNavigate={(sub) => setTab(sub)}
                onUploadClick={() => {
                  setTab('files');
                  setPendingCmdAction({ type: 'upload', nonce: Date.now() });
                }}
              />
            )}
            {tab === 'drop' && <DropPage />}
            {tab === 'highlights' && (
              <YearlyHighlightsPage
                onOpenViewer={(entry, list) => setViewerState({ entry, items: list })}
                onShareEntry={handleShareMediaEntry}
                onBack={() => setTab('memories')}
              />
            )}
            {tab === 'intelligence' && (
              <IntelligencePage
                online={online}
                onNavigateTab={(sub) => setTab((VALID_TABS.has(sub) ? sub : 'intelligence') as Tab)}
                onSearchQuery={(q) => {
                  setDockSearchQuery(q);
                  setTab('search');
                }}
                onOpenViewer={(entry, list) => setViewerState({ entry, items: list })}
              />
            )}
            {tab === 'intelligence_settings' && (
              <IntelligenceSettingsPage onBack={() => setTab('intelligence')} />
            )}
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
              <SettingsPage
                user={user}
                onLogout={handleLogout}
                themeMode={themeMode}
                onChangeTheme={handleSetTheme}
                onOpenIntelligenceSettings={() => setTab('intelligence_settings')}
              />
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
      </div>

      {/* True Floating Dynamic Island Navigation (no parent strip; floats centered over full-screen site) */}
      <nav className="c-dy-dock" aria-label="Primary navigation">
        {tab === 'search' ? (
          <div className="c-dy-search-bar">
            <button
              type="button"
              className="c-dy-search-back"
              aria-label="Back to navigation dock"
              onClick={() => setTab('photos')}
            >
              <ArrowLeft size={18} strokeWidth={1.8} />
            </button>
            <Search size={16} strokeWidth={1.8} style={{ color: 'var(--muted)', flexShrink: 0 }} />
            <input
              type="search"
              autoFocus
              className="c-dy-search-input"
              placeholder="Search photos, PDFs, docs, videos, 2026-08…"
              value={dockSearchQuery}
              onChange={(e) => setDockSearchQuery(e.target.value)}
            />
            {dockSearchQuery && (
              <button
                type="button"
                className="c-dy-search-clear"
                aria-label="Clear search"
                onClick={() => setDockSearchQuery('')}
              >
                <X size={16} strokeWidth={1.8} />
              </button>
            )}
          </div>
        ) : (
          <>
            <div className="c-dy-island">
              {navItems
                .filter((i) => i.id !== 'search')
                .map((item) => {
                  const active = tab === item.id || (item.id === 'library' && isLibrarySubRoute);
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
            </div>
            <button
              type="button"
              aria-label="Search media"
              className="c-dy-search-orb"
              onClick={() => setTab('search')}
            >
              <Search size={19} strokeWidth={1.8} />
            </button>
          </>
        )}
      </nav>

      {viewerState && (
        <PhotoViewerModal
          items={viewerState.items}
          initialEntry={viewerState.entry}
          onClose={() => setViewerState(null)}
          onItemUpdated={(updated) => {
            setViewerState((cur) =>
              cur
                ? {
                    entry: updated,
                    items: cur.items.map((i) => (i.entryId === updated.entryId ? updated : i)),
                  }
                : null
            );
            setPhotosRefreshNonce((n) => n + 1);
          }}
          onItemRemoved={() => {
            setPhotosRefreshNonce((n) => n + 1);
          }}
          onAddToAlbum={(ids) => setAlbumPickerIds(ids)}
          onShareEntry={handleShareMediaEntry}
        />
      )}

      {albumPickerIds && (
        <AddToAlbumModal
          entryIds={albumPickerIds}
          onClose={() => setAlbumPickerIds(null)}
          onAdded={(title) => {
            setPhotosRefreshNonce((n) => n + 1);
            setShareStatusMsg(`Added ${albumPickerIds.length} item(s) to "${title}"`);
          }}
        />
      )}

      {shareStatusMsg && (
        <div className="c-toast-stack">
          <div className="c-toast">
            <span style={{ fontSize: 'var(--text-xs)', wordBreak: 'break-all' }}>{shareStatusMsg}</span>
            <Button variant="ghost" size="sm" onClick={() => setShareStatusMsg(null)}>
              Dismiss
            </Button>
          </div>
        </div>
      )}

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
