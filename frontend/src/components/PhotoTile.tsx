import React, { useEffect, useRef, useState } from 'react';
import {
  Check,
  Cloud,
  File,
  FileArchive,
  FileCode,
  FileSpreadsheet,
  FileText,
  Film,
  Heart,
  Image as ImageIcon,
  Music,
  Play,
  Smartphone,
} from 'lucide-react';
import { formatBytes } from '../api/client';
import { useVault } from '../crypto/vaultContext';
import { FileEntry } from '../types';
import { getPeekedMemoryThumb, loadDecryptedThumbnail, subscribeThumbReady, thumbCacheKey } from '../utils/thumbLoader';

export function formatDurationBadge(ms?: number): string {
  if (!ms || ms <= 0) return '';
  const totalSec = Math.round(ms / 1000);
  const m = Math.floor(totalSec / 60);
  const s = totalSec % 60;
  return `${m}:${String(s).padStart(2, '0')}`;
}

interface PhotoTileProps {
  entry: FileEntry;
  vrk: Uint8Array | null;
  selected: boolean;
  selectionMode: boolean;
  showBackupBadge?: boolean;
  preserveAspect?: boolean;
  onClick: (entry: FileEntry, e: React.MouseEvent) => void;
  onToggleSelect: (entry: FileEntry, e: React.MouseEvent) => void;
  onToggleFavorite?: (entry: FileEntry, e: React.MouseEvent) => void;
}

export const PhotoTile: React.FC<PhotoTileProps> = React.memo(
  ({
    entry,
    vrk,
    selected,
    selectionMode,
    showBackupBadge = true,
    preserveAspect = false,
    onClick,
    onToggleSelect,
    onToggleFavorite,
  }) => {
    const vaultCtx = useVault();
    const key = thumbCacheKey(entry);
    const [thumbUrl, setThumbUrl] = useState<string | null>(() => getPeekedMemoryThumb(key));
    const [failed, setFailed] = useState(false);
    const [visible, setVisible] = useState(Boolean(thumbUrl));
    const hostRef = useRef<HTMLDivElement>(null);

    const lowerName = (entry.name || '').toLowerCase();
    const extMatch = lowerName.match(/\.([a-z0-9]{1,8})$/);
    const extBadge = (extMatch?.[1] || entry.mimeCategory || 'file').toUpperCase();
    const isVideo = entry.mediaKind === 'video' || entry.mimeCategory === 'video' || /\.(mp4|mkv|webm|mov|avi|3gp|m4v)$/.test(lowerName);
    const isPhoto =
      !isVideo &&
      (entry.mediaKind === 'photo' ||
        entry.mimeCategory === 'image' ||
        /\.(jpe?g|png|webp|gif|heic|heif|avif|bmp|svg)$/.test(lowerName));
    const isPdf = entry.mimeCategory === 'pdf' || lowerName.endsWith('.pdf');
    const isSheet = /\.(xlsx|xls|csv|ods)$/.test(lowerName) || entry.mimeCategory === 'spreadsheet';
    const isAudio = entry.mimeCategory === 'audio' || /\.(mp3|m4a|wav|ogg|flac|aac)$/.test(lowerName);
    const isArchive = entry.mimeCategory === 'archive' || /\.(zip|rar|7z|tar|gz)$/.test(lowerName);
    const isCodeOrText =
      entry.mimeCategory === 'text' ||
      /\.(txt|md|json|log|xml|yaml|yml|html|htm|css|js|ts|tsx|jsx|py|kt|java|sql|sh|ini|conf)$/.test(lowerName);
    const isDocumentLike = !isPhoto && !isVideo;
    const isInCloud = Boolean(entry.inDrive || entry.inCloudCache || entry.hasVideoCache);

    const fileKindVisual = (() => {
      if (isPdf) return { icon: <FileText size={26} strokeWidth={1.65} />, label: 'PDF', accent: '#EF4444' };
      if (isSheet) return { icon: <FileSpreadsheet size={26} strokeWidth={1.65} />, label: extBadge, accent: '#22C55E' };
      if (isAudio) return { icon: <Music size={26} strokeWidth={1.65} />, label: extBadge, accent: '#A855F7' };
      if (isArchive) return { icon: <FileArchive size={26} strokeWidth={1.65} />, label: extBadge, accent: '#F59E0B' };
      if (isCodeOrText) return { icon: <FileCode size={26} strokeWidth={1.65} />, label: extBadge, accent: '#38BDF8' };
      if (/\.(doc|docx|odt|rtf|ppt|pptx|odp)$/.test(lowerName) || entry.mediaKind === 'document' || entry.mimeCategory === 'document') {
        return { icon: <FileText size={26} strokeWidth={1.65} />, label: extBadge, accent: '#3B82F6' };
      }
      return { icon: <File size={26} strokeWidth={1.65} />, label: extBadge, accent: '#9CA3AF' };
    })();

    useEffect(() => {
      const mem = getPeekedMemoryThumb(key);
      if (mem) {
        setThumbUrl(mem);
        setFailed(false);
        return;
      }
      setThumbUrl(null);
      setFailed(false);
    }, [key]);

    useEffect(() => {
      if (visible) return;
      const el = hostRef.current;
      if (!el || typeof IntersectionObserver === 'undefined') {
        setVisible(true);
        return;
      }
      const io = new IntersectionObserver(
        (entries) => {
          if (entries.some((it) => it.isIntersecting)) {
            setVisible(true);
            io.disconnect();
          }
        },
        { rootMargin: '320px 0px' }
      );
      io.observe(el);
      return () => io.disconnect();
    }, [visible]);

    useEffect(() => {
      if (thumbUrl) return;
      return subscribeThumbReady(key, (url) => {
        setThumbUrl(url);
        setFailed(false);
      });
    }, [key, thumbUrl]);

    useEffect(() => {
      if (!visible || thumbUrl || !vrk || !entry.entryId || !entry.deviceId) return;
      const ctrl = new AbortController();
      loadDecryptedThumbnail(entry, vrk, ctrl.signal, vaultCtx).then((url) => {
        if (ctrl.signal.aborted) return;
        if (url) {
          setThumbUrl(url);
        } else {
          setFailed(true);
        }
      });
      return () => {
        ctrl.abort();
      };
    }, [visible, thumbUrl, vrk, entry, vaultCtx]);

    const aspect =
      preserveAspect && entry.width && entry.height && entry.width > 0 && entry.height > 0
        ? Math.max(0.65, Math.min(1.8, entry.width / entry.height))
        : 1;

    return (
      <div
        ref={hostRef}
        role="button"
        tabIndex={0}
        aria-label={entry.name || (isVideo ? 'Encrypted video' : 'Encrypted photo')}
        aria-selected={selected}
        className={`c-photo-tile ${selected ? 'is-selected' : ''}`}
        style={{
          aspectRatio: String(aspect),
          backgroundImage: !thumbUrl && entry.blurDataUrl ? `url(${entry.blurDataUrl})` : undefined,
          backgroundSize: 'cover',
          backgroundPosition: 'center',
        }}
        onClick={(e) => {
          if (selectionMode || e.shiftKey) {
            onToggleSelect(entry, e);
          } else {
            onClick(entry, e);
          }
        }}
        onKeyDown={(e) => {
          if (e.key === 'Enter' || e.key === ' ') {
            e.preventDefault();
            onClick(entry, e as unknown as React.MouseEvent);
          }
        }}
      >
        {thumbUrl ? (
          <img
            src={thumbUrl}
            alt={entry.name || 'File preview'}
            loading="lazy"
            decoding="async"
            style={{
              transform: selected ? 'scale(0.88)' : undefined,
              borderRadius: selected ? 6 : undefined,
            }}
          />
        ) : (
          <div
            style={{
              width: '100%',
              height: '100%',
              display: 'flex',
              flexDirection: 'column',
              alignItems: 'center',
              justifyContent: 'center',
              gap: 6,
              padding: '28px 10px 30px',
              background: entry.blurDataUrl ? 'rgba(0,0,0,0.18)' : 'var(--surface-2)',
              color: 'var(--muted)',
              backdropFilter: entry.blurDataUrl ? 'blur(14px)' : undefined,
            }}
          >
            {isDocumentLike ? (
              <>
                <div
                  style={{
                    width: 44,
                    height: 44,
                    borderRadius: 12,
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'center',
                    background: `${fileKindVisual.accent}20`,
                    color: fileKindVisual.accent,
                    border: `1px solid ${fileKindVisual.accent}44`,
                  }}
                >
                  {fileKindVisual.icon}
                </div>
                <span
                  style={{
                    padding: '2px 7px',
                    borderRadius: 999,
                    fontSize: 10,
                    fontWeight: 700,
                    letterSpacing: '0.04em',
                    background: `${fileKindVisual.accent}26`,
                    color: 'var(--text)',
                    border: `1px solid ${fileKindVisual.accent}44`,
                  }}
                >
                  {fileKindVisual.label}
                </span>
              </>
            ) : failed ? (
              isVideo ? <Film size={22} strokeWidth={1.5} /> : <ImageIcon size={22} strokeWidth={1.5} />
            ) : isVideo ? (
              <Film size={20} strokeWidth={1.5} />
            ) : null}
          </div>
        )}

        {/* Format + Filename footer for docs, PDFs, audio, archives, and failed previews */}
        {(isDocumentLike || (failed && Boolean(entry.name))) && (
          <div
            style={{
              position: 'absolute',
              left: 0,
              right: 0,
              bottom: 0,
              padding: '16px 8px 6px',
              background: 'linear-gradient(180deg, transparent 0%, rgba(0, 0, 0, 0.82) 55%)',
              color: '#FAFAFA',
              display: 'flex',
              flexDirection: 'column',
              gap: 1,
              pointerEvents: 'none',
            }}
          >
            <span
              style={{
                fontSize: 11,
                fontWeight: 600,
                lineHeight: 1.2,
                whiteSpace: 'nowrap',
                overflow: 'hidden',
                textOverflow: 'ellipsis',
              }}
              title={entry.name}
            >
              {entry.name || 'Encrypted file'}
            </span>
            <span style={{ fontSize: 10, color: '#D4D4D8', lineHeight: 1.15 }}>
              {isDocumentLike && thumbUrl ? `${fileKindVisual.label} · ` : ''}
              {formatBytes(entry.plainSize || entry.size || 0)}
            </span>
          </div>
        )}

        {/* Top-left selection toggle */}
        <button
          type="button"
          aria-label={selected ? 'Deselect' : 'Select'}
          onClick={(e) => {
            e.stopPropagation();
            onToggleSelect(entry, e);
          }}
          style={{
            position: 'absolute',
            top: 6,
            left: 6,
            width: 24,
            height: 24,
            borderRadius: '50%',
            border: selected ? 'none' : '1.5px solid rgba(255,255,255,0.8)',
            background: selected ? 'var(--accent)' : 'rgba(0,0,0,0.35)',
            color: selected ? 'var(--on-accent)' : '#FFFFFF',
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'center',
            cursor: 'pointer',
            opacity: selected || selectionMode ? 1 : 0.72,
            padding: 0,
          }}
        >
          {selected && <Check size={14} strokeWidth={2.5} />}
        </button>

        {/* Top-right Favorite & Backup status */}
        <div
          style={{
            position: 'absolute',
            top: 6,
            right: 6,
            display: 'flex',
            alignItems: 'center',
            gap: 4,
          }}
        >
          {onToggleFavorite && (
            <button
              type="button"
              aria-label={entry.isFavorite ? 'Remove favorite' : 'Favorite'}
              onClick={(e) => {
                e.stopPropagation();
                onToggleFavorite(entry, e);
              }}
              style={{
                width: 24,
                height: 24,
                borderRadius: '50%',
                border: 'none',
                background: 'rgba(0,0,0,0.42)',
                color: entry.isFavorite ? '#FAFAFA' : 'rgba(255,255,255,0.7)',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
                cursor: 'pointer',
                opacity: entry.isFavorite ? 1 : 0.75,
                padding: 0,
              }}
            >
              <Heart
                size={13}
                strokeWidth={2}
                fill={entry.isFavorite ? '#FAFAFA' : 'none'}
              />
            </button>
          )}
          {showBackupBadge && (
            <span
              title={isInCloud ? 'Backed up to Cloud' : 'Stored on Agent device'}
              style={{
                width: 20,
                height: 20,
                borderRadius: '50%',
                background: 'rgba(0,0,0,0.45)',
                color: isInCloud ? '#FFFFFF' : '#D4D4D8',
                display: 'inline-flex',
                alignItems: 'center',
                justifyContent: 'center',
              }}
            >
              {isInCloud ? <Cloud size={11} strokeWidth={2} /> : <Smartphone size={11} strokeWidth={2} />}
            </span>
          )}
        </div>

        {/* Bottom-right Video Duration + Play indicator */}
        {isVideo && (
          <div
            style={{
              position: 'absolute',
              right: 6,
              bottom: 6,
              display: 'inline-flex',
              alignItems: 'center',
              gap: 4,
              padding: '2px 6px',
              borderRadius: 6,
              background: 'rgba(0,0,0,0.68)',
              color: '#FFFFFF',
              fontSize: 11,
              fontWeight: 600,
              fontVariantNumeric: 'tabular-nums',
            }}
          >
            <Play size={10} fill="#FFFFFF" strokeWidth={0} />
            <span>{formatDurationBadge(entry.durationMs) || 'Video'}</span>
          </div>
        )}
      </div>
    );
  }
);
