import React from 'react';
import { Download, Eye, MoreHorizontal, Move, Pencil, Share2, Trash2 } from 'lucide-react';
import { formatBytes, formatTime } from '../api/client';
import { FileEntry } from '../types';
import { IconButton } from './Button';
import { EntryTypeIcon } from './FileCard';

interface FileRowProps {
  entry: FileEntry;
  isOnline: boolean;
  selected: boolean;
  onDownload: (entry: FileEntry) => void;
  onToggleSelect: (path: string, checked: boolean) => void;
  onOpen: (entry: FileEntry) => void;
  onShare: (entry: FileEntry) => void;
  onRename: (entry: FileEntry) => void;
  onMove: (entry: FileEntry) => void;
  onDelete: (entry: FileEntry) => void;
  onOpenMenu: (entry: FileEntry) => void;
}

export const FileRow: React.FC<FileRowProps> = React.memo(
  ({
    entry,
    isOnline,
    selected,
    onDownload,
    onToggleSelect,
    onOpen,
    onShare,
    onRename,
    onMove,
    onDelete,
    onOpenMenu,
  }) => {
    const canPreview = ['image', 'video', 'pdf', 'text'].includes(entry.mimeCategory);

    return (
      <div className={`c-file-row ${selected ? 'is-selected' : ''}`} role="row">
        <div>
          <input
            type="checkbox"
            checked={selected}
            aria-label={`Select ${entry.name}`}
            onChange={(ev) => onToggleSelect(entry.relativePath, ev.target.checked)}
            style={{ width: 16, height: 16, accentColor: 'var(--accent)', cursor: 'pointer' }}
          />
        </div>

        <button
          type="button"
          onClick={() => onOpen(entry)}
          style={{
            display: 'flex',
            alignItems: 'center',
            gap: 10,
            minWidth: 0,
            background: 'transparent',
            border: 'none',
            padding: 0,
            color: 'var(--text)',
            fontFamily: 'inherit',
            fontSize: 'var(--text-sm)',
            fontWeight: 500,
            cursor: 'pointer',
            textAlign: 'left',
          }}
        >
          <span
            style={{
              width: 30,
              height: 30,
              borderRadius: 9,
              background: 'var(--surface-2)',
              display: 'inline-flex',
              alignItems: 'center',
              justifyContent: 'center',
              flexShrink: 0,
            }}
          >
            <EntryTypeIcon entry={entry} size={17} />
          </span>
          <span
            style={{
              overflow: 'hidden',
              textOverflow: 'ellipsis',
              whiteSpace: 'nowrap',
            }}
            title={entry.name}
          >
            {entry.name}
          </span>
        </button>

        <div className="tabular-nums" style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
          {entry.isDir ? 'Folder' : formatBytes(entry.size)}
        </div>

        <div
          className="c-file-row__date tabular-nums"
          style={{
            fontSize: 'var(--text-xs)',
            color: 'var(--muted)',
            overflow: 'hidden',
            textOverflow: 'ellipsis',
            whiteSpace: 'nowrap',
          }}
        >
          {formatTime(entry.modifiedAt)}
        </div>

        <div style={{ display: 'flex', justifyContent: 'flex-end', alignItems: 'center', gap: 4 }}>
          {isOnline && (
            <>
              <div className="c-file-row__desktop-actions" style={{ display: 'inline-flex', gap: 4 }}>
                {!entry.isDir && canPreview && (
                  <IconButton variant="ghost" aria-label={`Preview ${entry.name}`} title="Preview" onClick={() => onOpen(entry)} style={{ width: 30, height: 30 }}>
                    <Eye size={14} strokeWidth={1.75} />
                  </IconButton>
                )}
                {!entry.isDir && (
                  <IconButton
                    variant="ghost"
                    aria-label={`Download ${entry.name}`}
                    title="Decrypt & Download"
                    onClick={() => onDownload(entry)}
                    style={{ width: 30, height: 30 }}
                  >
                    <Download size={14} strokeWidth={1.75} />
                  </IconButton>
                )}
                {!entry.isDir && (
                  <IconButton variant="ghost" aria-label={`Share ${entry.name}`} title="Share" onClick={() => onShare(entry)} style={{ width: 30, height: 30 }}>
                    <Share2 size={14} strokeWidth={1.75} />
                  </IconButton>
                )}
                <IconButton variant="ghost" aria-label={`Rename ${entry.name}`} title="Rename" onClick={() => onRename(entry)} style={{ width: 30, height: 30 }}>
                  <Pencil size={14} strokeWidth={1.75} />
                </IconButton>
                <IconButton variant="ghost" aria-label={`Move ${entry.name}`} title="Move" onClick={() => onMove(entry)} style={{ width: 30, height: 30 }}>
                  <Move size={14} strokeWidth={1.75} />
                </IconButton>
                <IconButton variant="ghost" aria-label={`Delete ${entry.name}`} title="Delete" onClick={() => onDelete(entry)} style={{ width: 30, height: 30, color: 'var(--danger)' }}>
                  <Trash2 size={14} strokeWidth={1.75} />
                </IconButton>
              </div>
              <IconButton
                variant="ghost"
                aria-label={`More actions for ${entry.name}`}
                onClick={() => onOpenMenu(entry)}
                className="c-mobile-only"
                style={{ width: 34, height: 34 }}
              >
                <MoreHorizontal size={16} strokeWidth={1.75} />
              </IconButton>
            </>
          )}
        </div>
      </div>
    );
  }
);
