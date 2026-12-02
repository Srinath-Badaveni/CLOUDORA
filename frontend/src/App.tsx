import React, { useCallback, useEffect, useState } from 'react';
import {
  ArrowUpDown, Clock, Database, Download, FileText, FolderOpen, HardDrive, Home, Image,
  LayoutDashboard, LogOut, RefreshCw, Settings, Share2, Smartphone, User as UserIcon, Video, Wifi, WifiOff,
} from 'lucide-react';
import { apiFetch } from './api/client';
import { usePwa } from './hooks/usePwa';
import { AuthPage } from './pages/AuthPage';
import { DashboardPage } from './pages/DashboardPage';
import { DevicesPage } from './pages/DevicesPage';
import { FilesPage } from './pages/FilesPage';
import { SettingsPage } from './pages/SettingsPage';
import { SharesPage } from './pages/SharesPage';
import { TransfersPage } from './pages/TransfersPage';
import { Device, FileEntry, TransferRecord, User } from './types';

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
  | 'shares'
  | 'devices'
  | 'settings'
  | 'profile';

const TAB_TITLES: Record<Tab, string> = {
  dashboard: 'Dashboard',
  files: 'My Files',
  internal: 'Internal Storage',
  microsd: 'SD Card',
  photos: 'Photos',
  videos: 'Videos',
  documents: 'Documents',
  recent: 'Recent Files',
  transfers: 'Upload Manager',
  shares: 'Shared Files',
  devices: 'Device Management',
  settings: 'Settings',
  profile: 'Account & Device',
};

export const App: React.FC = () => {
  const [user, setUser] = useState<User | null>(null);
  const [checkingAuth, setCheckingAuth] = useState(true);
  const [tab, setTab] = useState<Tab>('dashboard');
  const [devices, setDevices] = useState<Device[]>([]);
  const [recentFiles, setRecentFiles] = useState<(FileEntry & { deviceName?: string })[]>([]);
  const [transfers, setTransfers] = useState<TransferRecord[]>([]);
  const [filesTarget, setFilesTarget] = useState<{ deviceId?: string; volume: 'internal' | 'microsd' }>({
    volume: 'internal',
  });
  const pwa = usePwa();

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
          msg.type === 'UPLOAD_PROGRESS'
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
    await apiFetch('/api/auth/logout', { method: 'POST' });
    setUser(null);
  };

  if (checkingAuth) {
    return <div style={{ padding: 40, color: 'var(--muted)' }}>Loading Cloudora...</div>;
  }

  if (!user) {
    return <AuthPage onAuthed={(u) => setUser(u)} />;
  }

  const navGroups: { title: string; items: { id: Tab; label: string; icon: React.ReactNode }[] }[] = [
    {
      title: 'Overview',
      items: [{ id: 'dashboard', label: 'Dashboard', icon: <LayoutDashboard size={16} /> }],
    },
    {
      title: 'Storage',
      items: [
        { id: 'files', label: 'My Files', icon: <FolderOpen size={16} /> },
        { id: 'internal', label: 'Internal Storage', icon: <HardDrive size={16} /> },
        { id: 'microsd', label: 'SD Card', icon: <Database size={16} /> },
        { id: 'recent', label: 'Recent Files', icon: <Clock size={16} /> },
      ],
    },
    {
      title: 'Media',
      items: [
        { id: 'photos', label: 'Photos', icon: <Image size={16} /> },
        { id: 'videos', label: 'Videos', icon: <Video size={16} /> },
        { id: 'documents', label: 'Documents', icon: <FileText size={16} /> },
      ],
    },
    {
      title: 'System',
      items: [
        { id: 'transfers', label: 'Upload Manager', icon: <ArrowUpDown size={16} /> },
        { id: 'shares', label: 'Shared Files', icon: <Share2 size={16} /> },
        { id: 'devices', label: 'Device Management', icon: <Smartphone size={16} /> },
        { id: 'settings', label: 'Settings', icon: <Settings size={16} /> },
      ],
    },
  ];

  const primaryDevice = devices.find((d) => d.status !== 'revoked') || devices[0];

  return (
    <div className="layout">
      <aside className="sidebar">
        <div className="brand">
          <img src="/icons/logo.png" alt="Cloudora" width={28} height={28} style={{ borderRadius: 6 }} />
          <span>Cloudora</span>
        </div>

        {navGroups.map((group) => (
          <React.Fragment key={group.title}>
            <div className="nav-section">{group.title}</div>
            {group.items.map((item) => (
              <button
                key={item.id}
                className={`nav-item ${tab === item.id ? 'active' : ''}`}
                onClick={() => setTab(item.id)}
              >
                {item.icon}
                <span>{item.label}</span>
              </button>
            ))}
          </React.Fragment>
        ))}

        <div style={{ flex: 1 }} />

        {pwa.canInstall && (
          <button className="btn-primary" style={{ marginBottom: 8 }} onClick={pwa.promptInstall}>
            <Download size={15} style={{ verticalAlign: 'middle', marginRight: 6 }} />
            Install App
          </button>
        )}

        <button className="nav-item" onClick={handleLogout}>
          <LogOut size={16} />
          <span>Sign Out</span>
        </button>
      </aside>

      <div className="content-shell">
        <header className="topbar">
          <h2 style={{ margin: 0, fontSize: '1.1rem', fontWeight: 600 }}>{TAB_TITLES[tab]}</h2>
          <div style={{ display: 'flex', alignItems: 'center', gap: 12 }}>
            {primaryDevice && (
              <span className={`badge ${primaryDevice.status === 'online' ? 'badge-ok' : 'badge-danger'}`}>
                {primaryDevice.status === 'online' ? <Wifi size={12} /> : <WifiOff size={12} />}
                {primaryDevice.deviceName} • {primaryDevice.status}
              </span>
            )}
            <span style={{ fontSize: '0.82rem', color: 'var(--muted)' }}>{user.displayName}</span>
          </div>
        </header>

        <header className="mobile-topbar">
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontWeight: 700 }}>
            <img src="/icons/logo.png" alt="Cloudora" width={24} height={24} style={{ borderRadius: 6 }} />
            <span>{TAB_TITLES[tab]}</span>
          </div>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            {primaryDevice && (
              <span className={`badge ${primaryDevice.status === 'online' ? 'badge-ok' : 'badge-danger'}`}>
                {primaryDevice.status}
              </span>
            )}
            {pwa.canInstall && (
              <button className="btn-primary" style={{ padding: '5px 10px', fontSize: '0.76rem' }} onClick={pwa.promptInstall}>
                Install
              </button>
            )}
          </div>
        </header>

        <main className="main">
          {pwa.hasUpdate && (
            <div
              className="card"
              style={{
                marginBottom: 14,
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
                borderColor: 'var(--accent)',
              }}
            >
              <span style={{ fontSize: '0.88rem' }}>A new version of Cloudora is ready.</span>
              <button className="btn-primary" onClick={pwa.applyUpdate}>
                <RefreshCw size={13} style={{ verticalAlign: 'middle', marginRight: 6 }} />
                Reload
              </button>
            </div>
          )}

          {tab === 'dashboard' && (
            <DashboardPage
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
              onGoDevices={() => setTab('devices')}
            />
          )}

          {tab === 'files' && (
            <FilesPage
              devices={devices}
              initialDeviceId={filesTarget.deviceId}
              initialVolume={filesTarget.volume}
            />
          )}

          {tab === 'internal' && <FilesPage devices={devices} initialVolume="internal" title="Internal Storage" />}
          {tab === 'microsd' && <FilesPage devices={devices} initialVolume="microsd" title="Portable microSD" />}
          {tab === 'photos' && <FilesPage devices={devices} categoryFilter="image" title="Photos" />}
          {tab === 'videos' && <FilesPage devices={devices} categoryFilter="video" title="Videos" />}
          {tab === 'documents' && <FilesPage devices={devices} categoryFilter="document" title="Documents" />}

          {tab === 'recent' && (
            <div className="card">
              <h3 style={{ marginTop: 0 }}>Recent Files</h3>
              {recentFiles.length === 0 ? (
                <p style={{ color: 'var(--muted)' }}>No cached recent files yet. Browse a folder in My Files first.</p>
              ) : (
                recentFiles.map((f) => (
                  <div
                    key={`${f.volumeKey}:${f.relativePath}`}
                    style={{
                      display: 'flex',
                      justifyContent: 'space-between',
                      padding: '10px 0',
                      borderBottom: '1px solid var(--border)',
                    }}
                  >
                    <span>{f.name}</span>
                    <span style={{ color: 'var(--muted)', fontSize: '0.85rem' }}>{f.volumeKey}</span>
                  </div>
                ))
              )}
            </div>
          )}

          {tab === 'transfers' && <TransfersPage transfers={transfers} onReload={loadData} />}
          {tab === 'shares' && <SharesPage />}
          {tab === 'devices' && <DevicesPage devices={devices} onReload={loadData} />}
          {tab === 'settings' && <SettingsPage user={user} onLogout={handleLogout} />}

          {tab === 'profile' && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
              <SettingsPage user={user} onLogout={handleLogout} />
              <DevicesPage devices={devices} onReload={loadData} />
            </div>
          )}
        </main>
      </div>

      <nav className="mobile-bottom-nav">
        <button className={`mobile-nav-btn ${tab === 'dashboard' ? 'active' : ''}`} onClick={() => setTab('dashboard')}>
          <Home size={19} />
          <span>Home</span>
        </button>
        <button className={`mobile-nav-btn ${tab === 'files' ? 'active' : ''}`} onClick={() => setTab('files')}>
          <FolderOpen size={19} />
          <span>Files</span>
        </button>
        <button className={`mobile-nav-btn ${tab === 'transfers' ? 'active' : ''}`} onClick={() => setTab('transfers')}>
          <ArrowUpDown size={19} />
          <span>Uploads</span>
        </button>
        <button className={`mobile-nav-btn ${tab === 'shares' ? 'active' : ''}`} onClick={() => setTab('shares')}>
          <Share2 size={19} />
          <span>Shared</span>
        </button>
        <button className={`mobile-nav-btn ${tab === 'profile' ? 'active' : ''}`} onClick={() => setTab('profile')}>
          <UserIcon size={19} />
          <span>Profile</span>
        </button>
      </nav>
    </div>
  );
};
