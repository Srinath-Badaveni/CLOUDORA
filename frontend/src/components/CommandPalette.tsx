import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  ArrowUpDown, FolderOpen, FolderPlus, LayoutDashboard, Moon, Search,
  Settings, Share2, Smartphone, Sun, Upload, X,
} from 'lucide-react';
import { FileEntry } from '../types';
import { EntryTypeIcon } from './FileCard';

export interface CommandPaletteAction {
  id: string;
  label: string;
  hint?: string;
  icon: React.ReactNode;
  onRun: () => void;
}

interface CommandPaletteProps {
  open: boolean;
  onClose: () => void;
  recentFiles: (FileEntry & { deviceName?: string })[];
  onNavigateTab: (tab: 'dashboard' | 'files' | 'transfers' | 'shares' | 'devices' | 'settings') => void;
  onTriggerUpload: () => void;
  onTriggerNewFolder: () => void;
  onOpenRecentFile: (file: FileEntry) => void;
  onCycleTheme: () => void;
  themeLabel: string;
}

export const CommandPalette: React.FC<CommandPaletteProps> = ({
  open,
  onClose,
  recentFiles,
  onNavigateTab,
  onTriggerUpload,
  onTriggerNewFolder,
  onOpenRecentFile,
  onCycleTheme,
  themeLabel,
}) => {
  const [query, setQuery] = useState('');
  const inputRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (open) {
      setQuery('');
      window.setTimeout(() => inputRef.current?.focus(), 20);
    }
  }, [open]);

  useEffect(() => {
    if (!open) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [open, onClose]);

  const actions: CommandPaletteAction[] = useMemo(
    () => [
      {
        id: 'go-dashboard',
        label: 'Go to Dashboard',
        hint: 'Tab',
        icon: <LayoutDashboard size={16} strokeWidth={1.75} />,
        onRun: () => { onNavigateTab('dashboard'); onClose(); },
      },
      {
        id: 'go-files',
        label: 'Go to My Files',
        hint: 'Tab',
        icon: <FolderOpen size={16} strokeWidth={1.75} />,
        onRun: () => { onNavigateTab('files'); onClose(); },
      },
      {
        id: 'action-upload',
        label: 'Upload Files to Cloud',
        hint: 'Action',
        icon: <Upload size={16} strokeWidth={1.75} />,
        onRun: () => { onClose(); onTriggerUpload(); },
      },
      {
        id: 'action-folder',
        label: 'Create New Folder',
        hint: 'Action',
        icon: <FolderPlus size={16} strokeWidth={1.75} />,
        onRun: () => { onClose(); onTriggerNewFolder(); },
      },
      {
        id: 'go-transfers',
        label: 'Go to Transfers',
        hint: 'Tab',
        icon: <ArrowUpDown size={16} strokeWidth={1.75} />,
        onRun: () => { onNavigateTab('transfers'); onClose(); },
      },
      {
        id: 'go-shares',
        label: 'Go to Shared Links',
        hint: 'Tab',
        icon: <Share2 size={16} strokeWidth={1.75} />,
        onRun: () => { onNavigateTab('shares'); onClose(); },
      },
      {
        id: 'go-devices',
        label: 'Go to Devices',
        hint: 'Tab',
        icon: <Smartphone size={16} strokeWidth={1.75} />,
        onRun: () => { onNavigateTab('devices'); onClose(); },
      },
      {
        id: 'go-settings',
        label: 'Go to Settings',
        hint: 'Tab',
        icon: <Settings size={16} strokeWidth={1.75} />,
        onRun: () => { onNavigateTab('settings'); onClose(); },
      },
      {
        id: 'toggle-theme',
        label: `Switch Theme (Current: ${themeLabel})`,
        hint: 'Appearance',
        icon: themeLabel === 'Light' ? <Sun size={16} strokeWidth={1.75} /> : <Moon size={16} strokeWidth={1.75} />,
        onRun: () => { onCycleTheme(); onClose(); },
      },
    ],
    [onNavigateTab, onClose, onTriggerUpload, onTriggerNewFolder, onCycleTheme, themeLabel]
  );

  const q = query.trim().toLowerCase();
  const filteredActions = useMemo(
    () => (q ? actions.filter((a) => (a.label ?? '').toLowerCase().includes(q)) : actions),
    [actions, q]
  );
  const filteredFiles = useMemo(
    () =>
      recentFiles
        .filter(
          (f) =>
            !q ||
            (f.name ?? '').toLowerCase().includes(q) ||
            (f.relativePath ?? '').toLowerCase().includes(q)
        )
        .slice(0, 6),
    [recentFiles, q]
  );

  if (!open) return null;

  return (
    <div className="c-backdrop" onClick={onClose} role="presentation" style={{ alignItems: 'flex-start', paddingTop: '10vh' }}>
      <div
        className="c-modal"
        style={{ maxWidth: 560, padding: 0, overflow: 'hidden' }}
        role="dialog"
        aria-modal="true"
        aria-label="Command palette"
        onClick={(e) => e.stopPropagation()}
      >
        <div
          style={{
            display: 'flex',
            alignItems: 'center',
            gap: 10,
            padding: '12px 16px',
            borderBottom: '1px solid var(--border)',
          }}
        >
          <Search size={18} strokeWidth={1.75} color="var(--accent)" />
          <input
            ref={inputRef}
            type="text"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            placeholder="Jump to tab, search recent files, or run an action..."
            style={{
              flex: 1,
              background: 'transparent',
              border: 'none',
              color: 'var(--text)',
              fontFamily: 'inherit',
              fontSize: 'var(--text-sm)',
              outline: 'none',
            }}
          />
          <button
            type="button"
            aria-label="Close command palette"
            onClick={onClose}
            style={{
              background: 'transparent',
              border: 'none',
              color: 'var(--muted)',
              cursor: 'pointer',
              display: 'inline-flex',
              padding: 4,
            }}
          >
            <X size={16} strokeWidth={1.75} />
          </button>
        </div>

        <div style={{ maxHeight: '60vh', overflowY: 'auto', padding: 10, display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div>
            <div style={{ fontSize: 11, fontWeight: 600, textTransform: 'uppercase', letterSpacing: '0.06em', color: 'var(--muted)', padding: '4px 10px' }}>
              Quick Actions & Navigation
            </div>
            {filteredActions.map((a) => (
              <button
                key={a.id}
                type="button"
                onClick={a.onRun}
                style={cmdRowStyle}
              >
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 10 }}>
                  <span style={{ color: 'var(--accent)' }}>{a.icon}</span>
                  <span>{a.label}</span>
                </span>
                {a.hint && <span className="c-kbd">{a.hint}</span>}
              </button>
            ))}
          </div>

          {filteredFiles.length > 0 && (
            <div>
              <div style={{ fontSize: 11, fontWeight: 600, textTransform: 'uppercase', letterSpacing: '0.06em', color: 'var(--muted)', padding: '4px 10px' }}>
                Recent Files
              </div>
              {filteredFiles.map((f, idx) => (
                <button
                  key={`${f.volumeKey}:${f.entryId || f.relativePath || idx}`}
                  type="button"
                  onClick={() => {
                    onOpenRecentFile(f);
                    onClose();
                  }}
                  style={cmdRowStyle}
                >
                  <span style={{ display: 'inline-flex', alignItems: 'center', gap: 10, minWidth: 0 }}>
                    <EntryTypeIcon entry={f} size={16} />
                    <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                      {f.name || 'Encrypted file'}
                    </span>
                  </span>
                  <span className="c-kbd">{f.volumeKey === 'microsd' ? 'SD' : 'Internal'}</span>
                </button>
              ))}
            </div>
          )}

          {filteredActions.length === 0 && filteredFiles.length === 0 && (
            <div style={{ padding: 24, textAlign: 'center', color: 'var(--muted)' }}>
              No matching commands or recent files.
            </div>
          )}
        </div>
      </div>
    </div>
  );
};

const cmdRowStyle: React.CSSProperties = {
  width: '100%',
  display: 'flex',
  alignItems: 'center',
  justifyContent: 'space-between',
  gap: 12,
  padding: '10px 12px',
  border: 'none',
  borderRadius: 12,
  background: 'transparent',
  color: 'var(--text)',
  fontFamily: 'inherit',
  fontSize: 'var(--text-sm)',
  cursor: 'pointer',
  textAlign: 'left',
};
