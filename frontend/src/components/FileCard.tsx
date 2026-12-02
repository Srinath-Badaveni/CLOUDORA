import React, { useEffect, useRef, useState } from 'react';
import {
  Download, Eye, File, FileText, Folder, Image as ImageIcon,
  MoreHorizontal, Move, Pencil, Play, Share2, Trash2, Video,
} from 'lucide-react';
import { formatBytes } from '../api/client';
import { FileEntry } from '../types';

export function EntryTypeIcon({ entry, size = 20 }: { entry: FileEntry; size?: number }) {
  if (entry.isDir) return <Folder size={size} strokeWidth={1.75} color="var(--accent)" />;
  if (entry.mimeCategory === 'image') return <ImageIcon size={size} strokeWidth={1.75} color="var(--ok)" />;
  if (entry.mimeCategory === 'video') return <Video size={size} strokeWidth={1.75} color="var(--accent-2)" />;
  if (entry.mimeCategory === 'pdf') return <FileText size={size} strokeWidth={1.75} color="var(--danger)" />;
  if (entry.mimeCategory === 'text' || entry.mimeCategory === 'document') {
    return <FileText size={size} strokeWidth={1.75} color="var(--warn)" />;
  }
  return <File size={size} strokeWidth={1.75} color="var(--muted)" />;
}

interface FileCardProps {
  entry: FileEntry;
  deviceId: string;
  isOnline: boolean;
  selected: boolean;
  downloadUrl: string;
  onToggleSelect: (path: string, checked: boolean) => void;
  onOpen: (entry: FileEntry) => void;
  onShare: (entry: FileEntry) => void;
  onRename: (entry: FileEntry) => void;
  onMove: (entry: FileEntry) => void;
  onDelete: (entry: FileEntry) => void;
  onOpenMenu: (entry: FileEntry) => void;
}

export const FileCard: React.FC<FileCardProps> = React.memo(
  ({
    entry,
    deviceId,
    isOnline,
    selected,
    downloadUrl,
    onToggleSelect,
    onOpen,
    onShare,
    onRename,
    onMove,
    onDelete,
    onOpenMenu,
  }) => {
    const thumbRef = useRef<HTMLDivElement>(null);
    const [inView, setInView] = useState(false);
    const [thumbFailed, setThumbFailed] = useState(false);

    useEffect(() => {
      const el = thumbRef.current;
      if (!el || typeof IntersectionObserver === 'undefined') {
        setInView(true);
        return;
      }
      const obs = new IntersectionObserver(
        (items) => {
          if (items.some((i) => i.isIntersecting)) {
            setInView(true);
            obs.disconnect();
          }
        },
        { rootMargin: '160px' }
      );
      obs.observe(el);
      return () => obs.disconnect();
    }, []);

    const isMedia = !entry.isDir && (entry.mimeCategory === 'image' || entry.mimeCategory === 'video');
    const thumbSrc = `/api/files/thumbnail?deviceId=${encodeURIComponent(deviceId)}&volumeKey=${encodeURIComponent(entry.volumeKey)}&path=${encodeURIComponent(entry.relativePath)}`;

    return (
      <article className={`c-file-card ${selected ? 'is-selected' : ''}`}>
        <div
          ref={thumbRef}
          className="c-file-card__thumb"
          onClick={() => onOpen(entry)}
          role="button"
          tabIndex={0}
          aria-label={`Open ${entry.name}`}
          onKeyDown={(ev) => {
            if (ev.key === 'Enter' || ev.key === ' ') {
              ev.preventDefault();
              onOpen(entry);
            }
          }}
        >
          <input
            type="checkbox"
            checked={selected}
            aria-label={`Select ${entry.name}`}
            onClick={(ev) => ev.stopPropagation()}
            onChange={(ev) => onToggleSelect(entry.relativePath, ev.target.checked)}
            style={{
              position: 'absolute',
              top: 10,
              left: 10,
              zIndex: 5,
              width: 18,
              height: 18,
              accentColor: 'var(--accent)',
              cursor: 'pointer',
            }}
          />

          {isMedia && isOnline && inView && !thumbFailed ? (
            <img
              src={thumbSrc}
              alt={entry.name}
              width={240}
              height={180}
              loading="lazy"
              decoding="async"
              sizes="(max-width: 600px) 160px, 240px"
              onError={() => setThumbFailed(true)}
            />
          ) : (
            <EntryTypeIcon entry={entry} size={42} />
          )}

          {entry.mimeCategory === 'video' && (
            <>
              <div
                style={{
                  position: 'absolute',
                  width: 42,
                  height: 42,
                  borderRadius: 'var(--radius-pill)',
                  background: 'rgba(12, 10, 20, 0.72)',
                  border: '1px solid rgba(255,255,255,0.2)',
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                  pointerEvents: 'none',
                }}
              >
                <Play size={18} strokeWidth={1.75} color="var(--on-accent)" fill="var(--on-accent)" />
              </div>
              <span
                style={{
                  position: 'absolute',
                  top: 10,
                  right: 10,
                  padding: '2px 8px',
                  borderRadius: 'var(--radius-pill)',
                  background: 'rgba(12, 10, 20, 0.78)',
                  color: 'var(--on-accent)',
                  fontSize: '11px',
                  fontWeight: 600,
                }}
              >
                VIDEO
              </span>
            </>
          )}

          {isOnline && (
            <div
              className="c-file-card__hover-actions"
              onClick={(ev) => ev.stopPropagation()}
            >
              {!entry.isDir && (
                <>
                  <button
                    type="button"
                    aria-label="Preview"
                    title="Preview"
                    onClick={() => onOpen(entry)}
                    style={hoverIconBtnStyle}
                  >
                    <Eye size={14} strokeWidth={1.75} />
                  </button>
                  <a
                    href={downloadUrl}
                    aria-label="Download"
                    title="Download"
                    style={hoverIconBtnStyle}
                  >
                    <Download size={14} strokeWidth={1.75} />
                  </a>
                  <button
                    type="button"
                    aria-label="Share"
                    title="Share"
                    onClick={() => onShare(entry)}
                    style={hoverIconBtnStyle}
                  >
                    <Share2 size={14} strokeWidth={1.75} />
                  </button>
                </>
              )}
              <button
                type="button"
                aria-label="Rename"
                title="Rename"
                onClick={() => onRename(entry)}
                style={hoverIconBtnStyle}
              >
                <Pencil size={14} strokeWidth={1.75} />
              </button>
              <button
                type="button"
                aria-label="Move"
                title="Move"
                onClick={() => onMove(entry)}
                style={hoverIconBtnStyle}
              >
                <Move size={14} strokeWidth={1.75} />
              </button>
              <button
                type="button"
                aria-label="Delete"
                title="Delete"
                onClick={() => onDelete(entry)}
                style={{ ...hoverIconBtnStyle, color: 'var(--danger)' }}
              >
                <Trash2 size={14} strokeWidth={1.75} />
              </button>
            </div>
          )}
        </div>

        <div className="c-file-card__body">
          <div
            style={{ minWidth: 0, flex: 1, cursor: 'pointer' }}
            onClick={() => onOpen(entry)}
          >
            <div
              style={{
                fontWeight: 600,
                fontSize: 'var(--text-sm)',
                overflow: 'hidden',
                textOverflow: 'ellipsis',
                whiteSpace: 'nowrap',
              }}
              title={entry.name}
            >
              {entry.name}
            </div>
            <div className="tabular-nums" style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              {entry.isDir ? 'Folder' : formatBytes(entry.size)}
            </div>
          </div>

          {isOnline && (
            <button
              type="button"
              aria-label={`Actions for ${entry.name}`}
              onClick={() => onOpenMenu(entry)}
              className="c-icon-btn c-icon-btn--ghost"
              style={{ width: 32, height: 32 }}
            >
              <MoreHorizontal size={16} strokeWidth={1.75} />
            </button>
          )}
        </div>
      </article>
    );
  }
);

const hoverIconBtnStyle: React.CSSProperties = {
  width: 28,
  height: 28,
  borderRadius: 8,
  border: 'none',
  background: 'rgba(255,255,255,0.08)',
  color: 'var(--on-accent)',
  display: 'inline-flex',
  alignItems: 'center',
  justifyContent: 'center',
  cursor: 'pointer',
};
