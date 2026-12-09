import React, { useCallback, useEffect, useRef, useState } from 'react';
import {
  Archive,
  ChevronLeft,
  ChevronRight,
  Download,
  ExternalLink,
  FileText,
  FolderPlus,
  Heart,
  Info,
  RotateCcw,
  Share2,
  ShieldCheck,
  Trash2,
  X,
  ZoomIn,
  ZoomOut,
} from 'lucide-react';
import { apiFetch, formatBytes } from '../api/client';
import { useVault } from '../crypto/vaultContext';
import { FileEntry } from '../types';
import { decryptEntryForViewer, prefetchViewerMedia } from '../utils/mediaDecrypt';
import { canStreamVideoProgressive, createProgressiveVideoStream } from '../utils/videoStreamSession';
import { getPeekedMemoryThumb, loadDecryptedThumbnail, prefetchNearbyThumbnails, thumbCacheKey } from '../utils/thumbLoader';

interface PhotoViewerModalProps {
  items: FileEntry[];
  initialEntry: FileEntry;
  onClose: () => void;
  onItemUpdated?: (updated: FileEntry) => void;
  onItemRemoved?: (entryId: string) => void;
  onAddToAlbum?: (entryIds: string[]) => void;
  onShareEntry?: (entry: FileEntry) => void;
}

export const PhotoViewerModal: React.FC<PhotoViewerModalProps> = ({
  items,
  initialEntry,
  onClose,
  onItemUpdated,
  onItemRemoved,
  onAddToAlbum,
  onShareEntry,
}) => {
  const vault = useVault();
  const [index, setIndex] = useState<number>(() => {
    const found = items.findIndex((i) => i.entryId === initialEntry.entryId && i.volumeKey === initialEntry.volumeKey);
    return found >= 0 ? found : 0;
  });
  const entry = items[index] || initialEntry;
  const lowerName = (entry.name || '').toLowerCase();
  const extBadge = (lowerName.match(/\.([a-z0-9]{1,8})$/)?.[1] || entry.mimeCategory || 'file').toUpperCase();
  const isVideo = entry.mediaKind === 'video' || entry.mimeCategory === 'video' || /\.(mp4|mkv|webm|mov|avi|3gp|m4v)$/.test(lowerName);
  const isPdf = entry.mimeCategory === 'pdf' || lowerName.endsWith('.pdf');
  const isSpreadsheet = entry.mimeCategory === 'spreadsheet' || /\.(xlsx|xls|ods|csv)$/.test(lowerName);
  const isAudio = entry.mimeCategory === 'audio' || /\.(mp3|m4a|wav|ogg|flac|aac)$/.test(lowerName);
  const isText =
    !isSpreadsheet &&
    (entry.mimeCategory === 'text' ||
      /\.(txt|md|json|log|xml|yaml|yml|html|htm|css|js|ts|tsx|jsx|py|kt|java|sql|sh|ini|conf)$/.test(lowerName));
  const isImage =
    !isVideo &&
    !isPdf &&
    !isSpreadsheet &&
    !isAudio &&
    !isText &&
    (entry.mediaKind === 'photo' ||
      entry.mimeCategory === 'image' ||
      /\.(jpe?g|png|webp|gif|heic|heif|avif|bmp|svg)$/.test(lowerName));

  const [mediaUrl, setMediaUrl] = useState<string | null>(null);
  const [textContent, setTextContent] = useState<string | null>(null);
  const [sheets, setSheets] = useState<Array<{ name: string; rows: string[][] }>>([]);
  const [activeSheetIdx, setActiveSheetIdx] = useState(0);
  const [thumbFallbackUrl, setThumbFallbackUrl] = useState<string | null>(null);
  const [isPartialPreview, setIsPartialPreview] = useState(false);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [chromeVisible, setChromeVisible] = useState(true);
  const [infoOpen, setInfoOpen] = useState(false);

  // Zoom / Pan state
  const [scale, setScale] = useState(1);
  const [offset, setOffset] = useState({ x: 0, y: 0 });
  const dragStartRef = useRef<{ x: number; y: number; origX: number; origY: number } | null>(null);
  const touchStartXRef = useRef<number | null>(null);
  const activeStreamDestroyRef = useRef<(() => void) | null>(null);
  const loadSeqRef = useRef(0);
  const streamFallbackRef = useRef<string | null>(null);

  const hasPrev = index > 0;
  const hasNext = index < items.length - 1;

  const goPrev = useCallback(() => {
    if (index > 0) {
      setIndex((i) => i - 1);
      setScale(1);
      setOffset({ x: 0, y: 0 });
    }
  }, [index]);

  const goNext = useCallback(() => {
    if (index < items.length - 1) {
      setIndex((i) => i + 1);
      setScale(1);
      setOffset({ x: 0, y: 0 });
    }
  }, [index, items.length]);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        if (infoOpen) setInfoOpen(false);
        else onClose();
      } else if (e.key === 'ArrowLeft') {
        goPrev();
      } else if (e.key === 'ArrowRight') {
        goNext();
      } else if (e.key === 'i' || e.key === 'I') {
        setInfoOpen((o) => !o);
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose, goPrev, goNext, infoOpen]);

  const loadFullMedia = useCallback(
    async (target: FileEntry, quality: 'standard' | 'original' = 'standard', skipProgressive = false) => {
      const seq = ++loadSeqRef.current;
      activeStreamDestroyRef.current?.();
      activeStreamDestroyRef.current = null;
      if (!skipProgressive) {
        streamFallbackRef.current = null;
      }

      setLoading(true);
      setError(null);
      setIsPartialPreview(false);
      setTextContent(null);
      setSheets([]);
      setActiveSheetIdx(0);

      const memThumb = getPeekedMemoryThumb(thumbCacheKey(target));
      setThumbFallbackUrl(memThumb || target.blurDataUrl || null);
      if (!memThumb && vault.vrk) {
        void loadDecryptedThumbnail(target, vault.vrk, undefined, vault).then((u) => {
          if (u && seq === loadSeqRef.current) setThumbFallbackUrl(u);
        });
      }

      try {
        const targetLower = (target.name || '').toLowerCase();
        const targetIsVideo =
          target.mediaKind === 'video' ||
          target.mimeCategory === 'video' ||
          /\.(mp4|mkv|webm|mov|avi|3gp|m4v)$/.test(targetLower);

        if (
          !skipProgressive &&
          targetIsVideo &&
          vault.vrk &&
          (await canStreamVideoProgressive(target, quality))
        ) {
          const stream = await createProgressiveVideoStream(target, vault.vrk, vault, quality);
          if (seq !== loadSeqRef.current) {
            stream.destroy();
            return;
          }
          activeStreamDestroyRef.current = stream.destroy;
          setMediaUrl((prev) => {
            if (prev && prev.startsWith('blob:')) URL.revokeObjectURL(prev);
            return stream.streamUrl;
          });
          setIsPartialPreview(false);
          setLoading(false);
          return;
        }

        const res = await decryptEntryForViewer(target, vault.vrk, vault, { quality });
        if (seq !== loadSeqRef.current) return;
        const tLower = (target.name || '').toLowerCase();
        const tSheet = target.mimeCategory === 'spreadsheet' || /\.(xlsx|xls|ods|csv)$/.test(tLower);
        const tText =
          !tSheet &&
          (target.mimeCategory === 'text' ||
            /\.(txt|md|json|log|xml|yaml|yml|html|htm|css|js|ts|tsx|jsx|py|kt|java|sql|sh|ini|conf)$/.test(tLower));
        if (tSheet) {
          try {
            const XLSX = await import('xlsx');
            const ab = await res.blob.arrayBuffer();
            const wb = XLSX.read(ab, { type: 'array' });
            const parsed = wb.SheetNames.map((name) => {
              const ws = wb.Sheets[name];
              const rows = XLSX.utils.sheet_to_json(ws, { header: 1, raw: false }) as unknown[][];
              return {
                name,
                rows: rows.slice(0, 400).map((r) => (Array.isArray(r) ? r.map((c) => String(c ?? '')) : [])),
              };
            });
            setSheets(parsed);
          } catch {
            setTextContent(await res.blob.text().catch(() => ''));
          }
        } else if (tText) {
          const txt = await res.blob.text();
          setTextContent(txt.length > 300_000 ? `${txt.slice(0, 300_000)}\n\n…(truncated preview; download file for full contents)` : txt);
        }
        const url = URL.createObjectURL(res.blob);
        setMediaUrl((prev) => {
          if (prev && prev.startsWith('blob:')) URL.revokeObjectURL(prev);
          return url;
        });
        setIsPartialPreview(res.isPartialPreview);
      } catch (err) {
        if (seq === loadSeqRef.current) {
          setError(err instanceof Error ? err.message : 'Unable to decrypt media');
        }
      } finally {
        if (seq === loadSeqRef.current) {
          setLoading(false);
        }
      }
    },
    [vault]
  );

  useEffect(() => {
    let cancelled = false;
    activeStreamDestroyRef.current?.();
    activeStreamDestroyRef.current = null;
    setMediaUrl((prev) => {
      if (prev && prev.startsWith('blob:')) URL.revokeObjectURL(prev);
      return null;
    });
    if (!cancelled) {
      void loadFullMedia(entry, 'standard');
      // Prefetch adjacent thumbnails & full-res photo payloads smoothly
      const neighbors = [items[index + 1], items[index - 1], items[index + 2]].filter(Boolean);
      prefetchNearbyThumbnails(neighbors, vault.vrk, 3, vault);
      prefetchViewerMedia(neighbors, vault.vrk, vault);
    }
    return () => {
      cancelled = true;
    };
  }, [entry, index, items, loadFullMedia, vault.vrk]);

  useEffect(() => {
    return () => {
      activeStreamDestroyRef.current?.();
      activeStreamDestroyRef.current = null;
      setMediaUrl((prev) => {
        if (prev && prev.startsWith('blob:')) URL.revokeObjectURL(prev);
        return null;
      });
    };
  }, []);

  const toggleFavorite = async () => {
    if (!entry.entryId) return;
    const nextFav = !entry.isFavorite;
    onItemUpdated?.({ ...entry, isFavorite: nextFav });
    try {
      await apiFetch(`/api/photos/${encodeURIComponent(entry.entryId)}/flags`, {
        method: 'PATCH',
        body: JSON.stringify({ isFavorite: nextFav }),
      });
    } catch {
      onItemUpdated?.(entry);
    }
  };

  const toggleArchive = async () => {
    if (!entry.entryId) return;
    const nextArch = !entry.isArchived;
    onItemUpdated?.({ ...entry, isArchived: nextArch });
    try {
      await apiFetch(`/api/photos/${encodeURIComponent(entry.entryId)}/flags`, {
        method: 'PATCH',
        body: JSON.stringify({ isArchived: nextArch }),
      });
    } catch {
      onItemUpdated?.(entry);
    }
  };

  const moveToTrashOrRestore = async () => {
    if (!entry.entryId) return;
    const targetDeleted = !entry.isDeleted;
    try {
      await apiFetch('/api/photos/batch-flags', {
        method: 'POST',
        body: JSON.stringify({ entryIds: [entry.entryId], isDeleted: targetDeleted }),
      });
      onItemRemoved?.(entry.entryId);
      onClose();
    } catch {
      // ignore error
    }
  };

  const handleDownloadOriginal = async () => {
    try {
      let url = mediaUrl;
      if (!url || isPartialPreview || url.startsWith('/__cloudora_stream/')) {
        const full = await decryptEntryForViewer(entry, vault.vrk, vault, { quality: 'original' });
        url = URL.createObjectURL(full.blob);
      }
      const a = document.createElement('a');
      a.href = url;
      a.download = entry.name || `cloudora_${entry.entryId || 'media'}`;
      a.click();
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Download failed');
    }
  };

  const storageLabel = [
    entry.onAgent !== false ? 'Device Vault' : null,
    entry.inDrive ? 'Google Drive' : null,
    entry.inCloudCache && entry.cloudCacheProvider ? `Cloud (${entry.cloudCacheProvider})` : null,
    entry.hasVideoCache ? `Video Cache (${entry.videoCacheProvider || 'cache'})` : null,
  ]
    .filter(Boolean)
    .join(' · ') || entry.storageBackend || 'Device Vault';

  return (
    <div className="c-viewer-root" role="dialog" aria-modal="true" aria-label={entry.name || 'Media viewer'}>
      {/* Top Overlay Toolbar */}
      {chromeVisible && (
        <header
          style={{
            position: 'absolute',
            top: 0,
            left: 0,
            right: 0,
            zIndex: 5,
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            gap: 12,
            padding: '12px 16px',
            background: 'linear-gradient(180deg, rgba(0,0,0,0.82), transparent)',
          }}
        >
          <div style={{ display: 'flex', alignItems: 'center', gap: 10, minWidth: 0 }}>
            <button
              type="button"
              aria-label="Close viewer"
              onClick={onClose}
              style={iconBtnOverlay}
            >
              <X size={20} />
            </button>
            <div style={{ minWidth: 0 }}>
              <div style={{ fontSize: 14, fontWeight: 600, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                {entry.name || 'Encrypted Media'}
              </div>
              <div style={{ fontSize: 12, color: '#A1A1AA' }}>
                {index + 1} / {items.length}
                {entry.takenAt ? ` · ${new Date(entry.takenAt).toLocaleString()}` : ''}
              </div>
            </div>
          </div>

          <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
            {isImage && (
              <>
                <button type="button" aria-label="Zoom out" onClick={() => { setScale((s) => Math.max(1, s - 0.5)); if (scale <= 1.5) setOffset({ x: 0, y: 0 }); }} style={iconBtnOverlay}>
                  <ZoomOut size={18} />
                </button>
                <button type="button" aria-label="Zoom in" onClick={() => setScale((s) => Math.min(4, s + 0.75))} style={iconBtnOverlay}>
                  <ZoomIn size={18} />
                </button>
              </>
            )}
            <button type="button" aria-label="Favorite" onClick={toggleFavorite} style={iconBtnOverlay}>
              <Heart size={18} fill={entry.isFavorite ? '#FFFFFF' : 'none'} />
            </button>
            {onAddToAlbum && entry.entryId && (
              <button type="button" aria-label="Add to album" onClick={() => onAddToAlbum([entry.entryId!])} style={iconBtnOverlay}>
                <FolderPlus size={18} />
              </button>
            )}
            <button type="button" aria-label={entry.isArchived ? 'Unarchive' : 'Archive'} onClick={toggleArchive} style={iconBtnOverlay}>
              <Archive size={18} />
            </button>
            {onShareEntry && (
              <button type="button" aria-label="Share" onClick={() => onShareEntry(entry)} style={iconBtnOverlay}>
                <Share2 size={18} />
              </button>
            )}
            <button type="button" aria-label="Download original" onClick={handleDownloadOriginal} style={iconBtnOverlay}>
              <Download size={18} />
            </button>
            <button type="button" aria-label={entry.isDeleted ? 'Restore' : 'Move to trash'} onClick={moveToTrashOrRestore} style={iconBtnOverlay}>
              {entry.isDeleted ? <RotateCcw size={18} /> : <Trash2 size={18} />}
            </button>
            <button
              type="button"
              aria-label="Photo details"
              onClick={() => setInfoOpen((o) => !o)}
              style={{
                ...iconBtnOverlay,
                background: infoOpen ? '#FAFAFA' : 'rgba(255,255,255,0.12)',
                color: infoOpen ? '#09090B' : '#FFFFFF',
              }}
            >
              <Info size={18} />
            </button>
          </div>
        </header>
      )}

      {/* Stage Area */}
      <div
        style={{
          flex: 1,
          position: 'relative',
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'center',
          overflow: 'hidden',
          paddingRight: infoOpen ? 320 : 0,
        }}
        onClick={() => {
          if (isImage && scale === 1) setChromeVisible((c) => !c);
        }}
        onDoubleClick={() => {
          if (!isImage) return;
          if (scale > 1) {
            setScale(1);
            setOffset({ x: 0, y: 0 });
          } else {
            setScale(2.5);
          }
        }}
        onWheel={(e) => {
          if (!isImage) return;
          const next = Math.max(1, Math.min(4, scale + (e.deltaY < 0 ? 0.25 : -0.25)));
          setScale(next);
          if (next === 1) setOffset({ x: 0, y: 0 });
        }}
        onPointerDown={(e) => {
          if (!isImage || scale <= 1) return;
          dragStartRef.current = { x: e.clientX, y: e.clientY, origX: offset.x, origY: offset.y };
        }}
        onPointerMove={(e) => {
          const st = dragStartRef.current;
          if (!st) return;
          setOffset({ x: st.origX + (e.clientX - st.x), y: st.origY + (e.clientY - st.y) });
        }}
        onPointerUp={() => {
          dragStartRef.current = null;
        }}
        onTouchStart={(e) => {
          if (scale <= 1.05 && e.touches.length === 1) {
            touchStartXRef.current = e.touches[0].clientX;
          }
        }}
        onTouchEnd={(e) => {
          if (touchStartXRef.current !== null && scale <= 1.05 && e.changedTouches.length === 1) {
            const dx = e.changedTouches[0].clientX - touchStartXRef.current;
            if (dx > 60) goPrev();
            else if (dx < -60) goNext();
          }
          touchStartXRef.current = null;
        }}
      >
        {loading && thumbFallbackUrl && !isVideo && (
          <img
            src={thumbFallbackUrl}
            alt=""
            style={{
              maxWidth: '100%',
              maxHeight: '100%',
              objectFit: 'contain',
              filter: 'blur(12px)',
              opacity: 0.75,
            }}
          />
        )}

        {loading && (
          <div
            style={{
              position: 'absolute',
              bottom: 24,
              padding: '6px 14px',
              borderRadius: 999,
              background: 'rgba(18,18,22,0.85)',
              fontSize: 12,
              color: '#D4D4D8',
            }}
          >
            Decrypting zero-knowledge stream…
          </div>
        )}

        {error && (
          <div style={{ maxWidth: 420, padding: 24, textAlign: 'center', display: 'flex', flexDirection: 'column', gap: 12 }}>
            <div style={{ fontWeight: 600 }}>Unable to load media</div>
            <div style={{ fontSize: 13, color: '#A1A1AA' }}>{error}</div>
            <div>
              <button
                type="button"
                onClick={(e) => {
                  e.stopPropagation();
                  void loadFullMedia(entry, 'standard');
                }}
                style={{
                  padding: '8px 16px',
                  borderRadius: 8,
                  border: 'none',
                  background: '#FAFAFA',
                  color: '#09090B',
                  fontWeight: 600,
                  cursor: 'pointer',
                }}
              >
                Retry
              </button>
            </div>
          </div>
        )}

        {!error && mediaUrl && isVideo && (
          <div style={{ width: '100%', height: '100%', display: 'flex', flexDirection: 'column', alignItems: 'center', justifyContent: 'center' }} onClick={(e) => e.stopPropagation()}>
            <video
              src={mediaUrl}
              controls
              autoPlay
              playsInline
              onError={() => {
                if (mediaUrl.startsWith('/__cloudora_stream/') && streamFallbackRef.current !== (entry.entryId || 'err')) {
                  streamFallbackRef.current = entry.entryId || 'err';
                  void loadFullMedia(entry, 'original', true);
                }
              }}
              style={{ maxWidth: '100%', maxHeight: isPartialPreview ? 'calc(100vh - 130px)' : 'calc(100vh - 80px)' }}
            />
            {isPartialPreview && (
              <div style={{ marginTop: 10 }}>
                <button
                  type="button"
                  onClick={() => void loadFullMedia(entry, 'original')}
                  style={{
                    padding: '6px 14px',
                    borderRadius: 999,
                    border: '1px solid rgba(255,255,255,0.25)',
                    background: 'rgba(255,255,255,0.12)',
                    color: '#FFFFFF',
                    fontSize: 12,
                    fontWeight: 600,
                    cursor: 'pointer',
                  }}
                >
                  Load Full Original Video
                </button>
              </div>
            )}
          </div>
        )}

        {!error && mediaUrl && isImage && (
          <img
            src={mediaUrl}
            alt={entry.name}
            draggable={false}
            style={{
              maxWidth: '100%',
              maxHeight: '100%',
              objectFit: 'contain',
              transform: `translate(${offset.x}px, ${offset.y}px) scale(${scale})`,
              transition: dragStartRef.current ? 'none' : 'transform 140ms ease-out',
              cursor: scale > 1 ? 'grab' : 'default',
            }}
          />
        )}

        {!error && mediaUrl && isPdf && (
          <div
            style={{
              width: '100%',
              height: '100%',
              padding: '72px 16px 20px',
              display: 'flex',
              flexDirection: 'column',
              alignItems: 'center',
              gap: 10,
            }}
            onClick={(e) => e.stopPropagation()}
          >
            <iframe
              src={mediaUrl}
              title={entry.name || 'PDF Preview'}
              style={{
                width: '100%',
                maxWidth: 1040,
                flex: 1,
                minHeight: 0,
                border: 'none',
                borderRadius: 10,
                background: '#FFFFFF',
              }}
            />
          </div>
        )}

        {!error && mediaUrl && isAudio && (
          <div
            style={{
              maxWidth: 440,
              width: '90%',
              padding: 24,
              borderRadius: 16,
              background: '#151518',
              border: '1px solid rgba(255,255,255,0.14)',
              textAlign: 'center',
              display: 'flex',
              flexDirection: 'column',
              gap: 14,
            }}
            onClick={(e) => e.stopPropagation()}
          >
            <div style={{ fontWeight: 600, fontSize: 15, wordBreak: 'break-word' }}>{entry.name}</div>
            <audio key={mediaUrl} src={mediaUrl} controls autoPlay style={{ width: '100%' }} />
          </div>
        )}

        {!error && mediaUrl && isSpreadsheet && sheets.length > 0 && (
          <div
            style={{
              width: '100%',
              maxWidth: 1080,
              height: '100%',
              padding: '72px 16px 20px',
              display: 'flex',
              flexDirection: 'column',
              gap: 10,
            }}
            onClick={(e) => e.stopPropagation()}
          >
            <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
              <div className="c-scroll-row" style={{ gap: 6 }}>
                {sheets.map((s, idx) => (
                  <button
                    key={s.name}
                    type="button"
                    className={`c-chip ${activeSheetIdx === idx ? 'is-active' : ''}`}
                    onClick={() => setActiveSheetIdx(idx)}
                  >
                    {s.name}
                  </button>
                ))}
              </div>
              <span style={{ fontSize: 12, color: '#A1A1AA' }}>
                {sheets[activeSheetIdx]?.rows.length || 0} rows
              </span>
            </div>
            <div style={{ flex: 1, minHeight: 0, overflow: 'auto', borderRadius: 10, background: '#111114', border: '1px solid rgba(255,255,255,0.12)' }}>
              <table className="c-table">
                <tbody>
                  {(sheets[activeSheetIdx]?.rows || []).map((row, rIdx) => (
                    <tr key={rIdx} style={rIdx === 0 ? { background: 'rgba(255,255,255,0.06)', fontWeight: 600 } : undefined}>
                      {row.map((cell, cIdx) => (
                        <td key={cIdx} style={{ whiteSpace: 'nowrap', maxWidth: 280, overflow: 'hidden', textOverflow: 'ellipsis' }}>
                          {cell}
                        </td>
                      ))}
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        )}

        {!error && mediaUrl && textContent !== null && (
          <div
            style={{
              width: '100%',
              maxWidth: 960,
              height: '100%',
              padding: '72px 16px 20px',
              display: 'flex',
            }}
            onClick={(e) => e.stopPropagation()}
          >
            <pre
              style={{
                flex: 1,
                minHeight: 0,
                background: '#111114',
                color: '#FAFAFA',
                padding: 18,
                borderRadius: 12,
                border: '1px solid rgba(255,255,255,0.14)',
                overflow: 'auto',
                fontSize: '0.85rem',
                margin: 0,
                whiteSpace: 'pre-wrap',
                wordBreak: 'break-word',
              }}
            >
              {textContent}
            </pre>
          </div>
        )}

        {!error && mediaUrl && !isImage && !isVideo && !isPdf && !isAudio && !(isSpreadsheet && sheets.length > 0) && textContent === null && (
          <div
            style={{
              maxWidth: 440,
              width: '90%',
              padding: 24,
              borderRadius: 16,
              background: '#151518',
              border: '1px solid rgba(255,255,255,0.14)',
              textAlign: 'center',
              display: 'flex',
              flexDirection: 'column',
              alignItems: 'center',
              gap: 12,
            }}
            onClick={(e) => e.stopPropagation()}
          >
            <div
              style={{
                width: 56,
                height: 56,
                borderRadius: 14,
                background: 'rgba(255,255,255,0.08)',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
              }}
            >
              <FileText size={28} />
            </div>
            <div style={{ fontWeight: 600, fontSize: 16, wordBreak: 'break-word' }}>{entry.name || 'Encrypted File'}</div>
            <div style={{ fontSize: 13, color: '#A1A1AA' }}>
              {extBadge} · {formatBytes(entry.plainSize || entry.size || 0)}
            </div>
            <div style={{ display: 'flex', gap: 10, flexWrap: 'wrap', justifyContent: 'center', marginTop: 4 }}>
              <a
                href={mediaUrl}
                target="_blank"
                rel="noopener noreferrer"
                className="c-btn c-btn--secondary"
              >
                <ExternalLink size={15} />
                Open in Browser
              </a>
              <button type="button" className="c-btn c-btn--primary" onClick={handleDownloadOriginal}>
                <Download size={15} />
                Download File
              </button>
            </div>
          </div>
        )}

        {hasPrev && chromeVisible && (
          <button
            type="button"
            aria-label="Previous photo"
            onClick={(e) => {
              e.stopPropagation();
              goPrev();
            }}
            style={{ ...navArrowStyle, left: 16 }}
          >
            <ChevronLeft size={24} />
          </button>
        )}
        {hasNext && chromeVisible && (
          <button
            type="button"
            aria-label="Next photo"
            onClick={(e) => {
              e.stopPropagation();
              goNext();
            }}
            style={{ ...navArrowStyle, right: infoOpen ? 336 : 16 }}
          >
            <ChevronRight size={24} />
          </button>
        )}
      </div>

      {/* Info Drawer */}
      {infoOpen && (
        <aside
          onClick={(e) => e.stopPropagation()}
          style={{
            position: 'absolute',
            top: 0,
            right: 0,
            bottom: 0,
            width: 320,
            maxWidth: '92vw',
            zIndex: 8,
            background: '#111114',
            borderLeft: '1px solid rgba(255,255,255,0.12)',
            padding: '72px 18px 24px',
            overflowY: 'auto',
            display: 'flex',
            flexDirection: 'column',
            gap: 14,
          }}
        >
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
            <h3 style={{ margin: 0, fontSize: 15, fontWeight: 700 }}>Details</h3>
            <button type="button" onClick={() => setInfoOpen(false)} style={iconBtnOverlay}>
              <X size={16} />
            </button>
          </div>
          <InfoRow label="Filename" value={entry.name || 'Encrypted file'} />
          <InfoRow label="Capture Date" value={entry.takenAt ? new Date(entry.takenAt).toLocaleString() : 'Unavailable'} />
          <InfoRow label="Uploaded" value={entry.uploadedAt ? new Date(entry.uploadedAt).toLocaleString() : new Date(entry.modifiedAt).toLocaleString()} />
          <InfoRow
            label="Resolution"
            value={entry.width && entry.height ? `${entry.width} × ${entry.height}` : 'Not recorded'}
          />
          <InfoRow label="File Size" value={formatBytes(entry.plainSize || entry.size || 0)} />
          <InfoRow label="Type" value={`${entry.mediaKind || entry.mimeCategory || 'media'}${entry.isScreenshot ? ' (Screenshot)' : ''}`} />
          {(entry.cameraMake || entry.cameraModel) && (
            <InfoRow label="Camera" value={[entry.cameraMake, entry.cameraModel].filter(Boolean).join(' ')} />
          )}
          {(entry.locationLabel || (entry.gpsLat !== undefined && entry.gpsLon !== undefined)) && (
            <InfoRow
              label="Location"
              value={entry.locationLabel || `${entry.gpsLat?.toFixed(4)}, ${entry.gpsLon?.toFixed(4)}`}
            />
          )}
          <InfoRow
            label="Encryption"
            value={
              <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                <ShieldCheck size={14} />{' '}
                {entry.encryptionVersion || 'e2ee'}
                {entry.vaultId
                  ? ` · ${entry.vaultId.replace(/^vault_/, '')} vault · per-file FEK`
                  : ' · single-VRK fallback'}{' '}
                (keys remain on your devices)
              </span>
            }
          />
          <InfoRow label="Storage & Replicas" value={storageLabel} />
          <InfoRow
            label="Backup State"
            value={entry.inDrive || entry.inCloudCache || entry.hasVideoCache ? 'Backed up to Cloud' : 'On device only'}
          />
        </aside>
      )}
    </div>
  );
};

const InfoRow: React.FC<{ label: string; value: React.ReactNode }> = ({ label, value }) => (
  <div style={{ borderBottom: '1px solid rgba(255,255,255,0.08)', paddingBottom: 10 }}>
    <div style={{ fontSize: 11, color: '#9CA3AF', textTransform: 'uppercase', letterSpacing: '0.05em', marginBottom: 3 }}>
      {label}
    </div>
    <div style={{ fontSize: 13, color: '#FAFAFA', wordBreak: 'break-word' }}>{value}</div>
  </div>
);

const iconBtnOverlay: React.CSSProperties = {
  width: 36,
  height: 36,
  borderRadius: '50%',
  border: 'none',
  background: 'rgba(255,255,255,0.12)',
  color: '#FFFFFF',
  display: 'inline-flex',
  alignItems: 'center',
  justifyContent: 'center',
  cursor: 'pointer',
};

const navArrowStyle: React.CSSProperties = {
  position: 'absolute',
  top: '50%',
  transform: 'translateY(-50%)',
  width: 44,
  height: 44,
  borderRadius: '50%',
  border: '1px solid rgba(255,255,255,0.18)',
  background: 'rgba(0,0,0,0.55)',
  color: '#FFFFFF',
  display: 'inline-flex',
  alignItems: 'center',
  justifyContent: 'center',
  cursor: 'pointer',
};
