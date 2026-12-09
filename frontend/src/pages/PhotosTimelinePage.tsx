import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Archive,
  Calendar,
  CheckSquare,
  Download,
  FolderPlus,
  Heart,
  Image as ImageIcon,
  LayoutGrid,
  RefreshCw,
  Share2,
  Trash2,
  Upload,
  WifiOff,
  X,
} from 'lucide-react';
import { apiFetch } from '../api/client';
import { Button } from '../components/Button';
import { Card, StatusPill } from '../components/Card';
import { EmptyState } from '../components/EmptyState';
import { PhotoTile } from '../components/PhotoTile';
import { Skeleton } from '../components/Skeleton';
import { decryptMetadata } from '../crypto/e2ee';
import { useVault } from '../crypto/vaultContext';
import { FileEntry, TimelineMonthBucket } from '../types';
import { getCachedCatalogSnapshot, getCachedCatalogSnapshotRecord, putCachedCatalogSnapshot } from '../utils/localMediaCache';
import { prefetchNearbyThumbnails } from '../utils/thumbLoader';

type SortOrder = 'taken_desc' | 'taken_asc' | 'added_desc';
type GridDensity = 'compact' | 'comfortable' | 'aspect';

interface PhotosTimelinePageProps {
  onOpenViewer: (entry: FileEntry, allItems: FileEntry[]) => void;
  onAddToAlbum?: (entryIds: string[]) => void;
  onUploadClick?: () => void;
  onShareEntry?: (entry: FileEntry) => void;
  refreshNonce?: number;
}

function formatDayHeader(isoStr?: string): string {
  if (!isoStr) return 'Undated';
  const d = new Date(isoStr);
  if (Number.isNaN(d.getTime())) return 'Undated';
  const now = new Date();
  const todayStr = now.toISOString().slice(0, 10);
  const yestStr = new Date(now.getTime() - 86400000).toISOString().slice(0, 10);
  const target = d.toISOString().slice(0, 10);
  if (target === todayStr) return 'Today';
  if (target === yestStr) return 'Yesterday';
  return d.toLocaleDateString(undefined, {
    weekday: 'short',
    month: 'short',
    day: 'numeric',
    ...(d.getFullYear() !== now.getFullYear() ? { year: 'numeric' } : {}),
  });
}

function formatMonthLabel(ym: string): string {
  const [y, m] = ym.split('-').map(Number);
  if (!y || !m) return ym;
  return new Date(Date.UTC(y, m - 1, 1)).toLocaleDateString(undefined, { month: 'short', year: 'numeric', timeZone: 'UTC' });
}

export const PhotosTimelinePage: React.FC<PhotosTimelinePageProps> = ({
  onOpenViewer,
  onAddToAlbum,
  onUploadClick,
  onShareEntry,
  refreshNonce = 0,
}) => {
  const vaultCtx = useVault();
  const { vrk } = vaultCtx;
  const [items, setItems] = useState<FileEntry[]>([]);
  const [months, setMonths] = useState<TimelineMonthBucket[]>([]);
  const [nextCursor, setNextCursor] = useState<string | null>(null);
  const [hasMore, setHasMore] = useState(false);
  const [loading, setLoading] = useState(true);
  const [loadingMore, setLoadingMore] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [isOfflineCache, setIsOfflineCache] = useState(false);

  const [sortOrder, setSortOrder] = useState<SortOrder>('taken_desc');
  const [mediaFilter, setMediaFilter] = useState<'media' | 'photo' | 'video'>('media');
  const [density, setDensity] = useState<GridDensity>('comfortable');
  const [jumpMonth, setJumpMonth] = useState<string>('');
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set());
  const lastClickedIdxRef = useRef<number | null>(null);
  const sentinelRef = useRef<HTMLDivElement>(null);

  const inferDecryptedMediaKind = (name?: string, mimeCategory?: string): 'photo' | 'video' | 'document' | 'other' => {
    const mc = String(mimeCategory || '').toLowerCase();
    const n = String(name || '').toLowerCase();
    if (mc === 'image' || mc === 'photo' || /\.(jpe?g|png|webp|gif|heic|heif|avif|bmp|dng|raw)$/.test(n)) return 'photo';
    if (mc === 'video' || /\.(mp4|mkv|webm|mov|avi|3gp|m4v)$/.test(n)) return 'video';
    if (mc === 'pdf' || mc === 'text' || mc === 'document' || /\.(pdf|doc|docx|txt|md|csv|xlsx|xls|ppt|pptx)$/.test(n)) {
      return 'document';
    }
    return 'other';
  };

  const decryptItems = useCallback(
    async (rawList: FileEntry[]): Promise<{ items: FileEntry[]; backfilled: boolean }> => {
      if (!vrk) return { items: rawList, backfilled: false };
      const backfillUpdates: Array<Record<string, unknown>> = [];
      const resolved = await Promise.all(
        rawList.map(async (raw) => {
          if (
            raw.encryptedMeta &&
            raw.entryId &&
            (raw.encryptionVersion === 'e2ee-v1' ||
              raw.encryptionVersion === 'e2ee-v2' ||
              raw.encryptionVersion === 'e2ee-v3')
          ) {
            try {
              const meta = await decryptMetadata(vrk, raw.encryptedMeta, raw.entryId);
              const inferred = inferDecryptedMediaKind(meta.name || raw.name, meta.mimeCategory || raw.mimeCategory);
              const needsKindBackfill = !raw.mediaKind || raw.mediaKind === 'other';
              if (needsKindBackfill || (!raw.width && meta.width) || (meta.takenAt && meta.takenAt !== raw.takenAt)) {
                backfillUpdates.push({
                  entryId: raw.entryId,
                  mediaKind: raw.mediaKind && raw.mediaKind !== 'other' ? raw.mediaKind : inferred,
                  ...(meta.takenAt ? { takenAt: meta.takenAt } : {}),
                  ...(meta.isScreenshot !== undefined ? { isScreenshot: meta.isScreenshot } : {}),
                  ...(meta.width ? { width: meta.width } : {}),
                  ...(meta.height ? { height: meta.height } : {}),
                  ...(meta.durationMs !== undefined ? { durationMs: meta.durationMs } : {}),
                });
              }
              return {
                ...raw,
                name: meta.name || raw.name,
                relativePath: meta.relativePath || raw.relativePath,
                mimeCategory: meta.mimeCategory || raw.mimeCategory,
                mediaKind: raw.mediaKind && raw.mediaKind !== 'other' ? raw.mediaKind : inferred,
                size: meta.size || raw.size,
                takenAt: raw.takenAt || meta.takenAt || meta.modifiedAt || raw.modifiedAt,
                modifiedAt: meta.modifiedAt || raw.modifiedAt,
                width: raw.width || meta.width,
                height: raw.height || meta.height,
                durationMs: raw.durationMs ?? meta.durationMs,
                cameraMake: meta.cameraMake,
                cameraModel: meta.cameraModel,
                gpsLat: meta.gpsLat,
                gpsLon: meta.gpsLon,
                locationLabel: meta.locationLabel,
                blurDataUrl: meta.blurDataUrl,
                isScreenshot: raw.isScreenshot ?? meta.isScreenshot,
              };
            } catch {
              return raw;
            }
          }
          return raw;
        })
      );
      if (backfillUpdates.length > 0) {
        void apiFetch('/api/photos/backfill-kinds', {
          method: 'POST',
          body: JSON.stringify({
            updates: backfillUpdates,
            tzOffsetMinutes: new Date().getTimezoneOffset(),
          }),
        }).catch(() => {});
      }
      return { items: resolved, backfilled: backfillUpdates.length > 0 };
    },
    [vrk]
  );

  const loadMonths = useCallback(async () => {
    try {
      const resp = await apiFetch<{ months: TimelineMonthBucket[] }>('/api/photos/timeline/months');
      setMonths(resp.months || []);
    } catch {
      // ignore if offline
    }
  }, []);

  const fetchTimeline = useCallback(
    async (opts: { reset?: boolean; cursor?: string | null; month?: string } = {}) => {
      const isReset = Boolean(opts.reset);
      const snapshotKey = `photos:${mediaFilter}:${sortOrder}`;
      let paintedFromCache = false;
      if (isReset) {
        if (!opts.month) {
          const cachedRec = await getCachedCatalogSnapshotRecord(snapshotKey);
          if (cachedRec && cachedRec.items.length > 0) {
            setItems(cachedRec.items);
            setIsOfflineCache(false);
            setLoading(false);
            paintedFromCache = true;
            prefetchNearbyThumbnails(cachedRec.items, vrk, 120, vaultCtx);
          }
        }
        if (!paintedFromCache) {
          setLoading(true);
        }
        setError(null);
      } else {
        setLoadingMore(true);
      }
      try {
        const qs = new URLSearchParams({
          limit: '120',
          kind: mediaFilter,
          sort: sortOrder,
          includeUnclassified: '1',
          ...(opts.cursor ? { cursor: opts.cursor } : {}),
          ...(opts.month ? { month: opts.month } : {}),
        });
        const resp = await apiFetch<{
          items: FileEntry[];
          nextCursor: string | null;
          hasMore: boolean;
        }>(`/api/photos/timeline?${qs.toString()}`);

        const { items: decryptedAll, backfilled } = await decryptItems(resp.items || []);
        const decrypted = decryptedAll.filter((it) => {
          const mk = it.mediaKind || inferDecryptedMediaKind(it.name, it.mimeCategory);
          if (mediaFilter === 'photo') return mk === 'photo';
          if (mediaFilter === 'video') return mk === 'video';
          return mk === 'photo' || mk === 'video';
        });
        setIsOfflineCache(false);
        setNextCursor(resp.nextCursor || null);
        setHasMore(Boolean(resp.hasMore));
        setItems((prev) => {
          const merged = isReset ? decrypted : [...prev, ...decrypted];
          if (isReset && !opts.month) {
            void putCachedCatalogSnapshot(snapshotKey, merged, Date.now());
          }
          prefetchNearbyThumbnails(decrypted, vrk, 120, vaultCtx);
          return merged;
        });
        if (backfilled) {
          void loadMonths();
        }
      } catch (err) {
        if (isReset && !paintedFromCache) {
          const cached = await getCachedCatalogSnapshot(snapshotKey);
          if (cached && cached.length > 0) {
            setItems(cached);
            setIsOfflineCache(true);
            setHasMore(false);
          } else {
            setError(err instanceof Error ? err.message : 'Failed to load photo timeline');
          }
        } else if (isReset && paintedFromCache) {
          setIsOfflineCache(true);
          setHasMore(false);
        }
      } finally {
        setLoading(false);
        setLoadingMore(false);
      }
    },
    [mediaFilter, sortOrder, decryptItems, vrk, vaultCtx, loadMonths]
  );

  useEffect(() => {
    fetchTimeline({ reset: true, month: jumpMonth });
  }, [fetchTimeline, jumpMonth, refreshNonce]);

  useEffect(() => {
    loadMonths();
  }, [loadMonths, refreshNonce]);

  // Infinite cursor load
  useEffect(() => {
    const el = sentinelRef.current;
    if (!el || !hasMore || loadingMore || typeof IntersectionObserver === 'undefined') return;
    const io = new IntersectionObserver(
      (entries) => {
        if (entries.some((e) => e.isIntersecting) && nextCursor && !loadingMore) {
          fetchTimeline({ reset: false, cursor: nextCursor, month: jumpMonth });
        }
      },
      { rootMargin: '420px 0px' }
    );
    io.observe(el);
    return () => io.disconnect();
  }, [hasMore, loadingMore, nextCursor, fetchTimeline, jumpMonth]);

  // Group into chronological day sections
  const sections = useMemo(() => {
    const groups: { key: string; label: string; year: string; items: FileEntry[] }[] = [];
    const map = new Map<string, number>();
    for (const item of items) {
      const ts = sortOrder === 'added_desc' ? item.uploadedAt || item.modifiedAt : item.takenAt || item.modifiedAt;
      const dayKey = ts && !Number.isNaN(new Date(ts).getTime()) ? new Date(ts).toISOString().slice(0, 10) : 'undated';
      const existingIdx = map.get(dayKey);
      if (existingIdx !== undefined) {
        groups[existingIdx].items.push(item);
      } else {
        map.set(dayKey, groups.length);
        groups.push({
          key: dayKey,
          label: formatDayHeader(ts),
          year: dayKey.slice(0, 4),
          items: [item],
        });
      }
    }
    return groups;
  }, [items, sortOrder]);

  const flatEntryIdxMap = useMemo(() => {
    const map = new Map<string, number>();
    items.forEach((it, idx) => {
      if (it.entryId) map.set(it.entryId, idx);
    });
    return map;
  }, [items]);

  const toggleSelect = useCallback(
    (entry: FileEntry, e: React.MouseEvent) => {
      const eid = entry.entryId;
      if (!eid) return;
      const curIdx = flatEntryIdxMap.get(eid) ?? -1;
      setSelectedIds((prev) => {
        const next = new Set(prev);
        if (e.shiftKey && lastClickedIdxRef.current !== null && curIdx >= 0) {
          const lo = Math.min(lastClickedIdxRef.current, curIdx);
          const hi = Math.max(lastClickedIdxRef.current, curIdx);
          for (let i = lo; i <= hi; i++) {
            const id = items[i]?.entryId;
            if (id) next.add(id);
          }
        } else {
          if (next.has(eid)) next.delete(eid);
          else next.add(eid);
        }
        return next;
      });
      if (curIdx >= 0) lastClickedIdxRef.current = curIdx;
    },
    [flatEntryIdxMap, items]
  );

  const handleToggleFavorite = useCallback(async (entry: FileEntry) => {
    const eid = entry.entryId;
    if (!eid) return;
    const nextFav = !entry.isFavorite;
    // Optimistic update
    setItems((prev) => prev.map((it) => (it.entryId === eid ? { ...it, isFavorite: nextFav } : it)));
    try {
      await apiFetch(`/api/photos/${encodeURIComponent(eid)}/flags`, {
        method: 'PATCH',
        body: JSON.stringify({ isFavorite: nextFav }),
      });
    } catch {
      // Rollback on failure
      setItems((prev) => prev.map((it) => (it.entryId === eid ? { ...it, isFavorite: !nextFav } : it)));
    }
  }, []);

  const handleBatchAction = useCallback(
    async (action: 'favorite' | 'archive' | 'trash') => {
      const ids = Array.from(selectedIds);
      if (ids.length === 0) return;
      const prevItems = items;
      if (action === 'favorite') {
        setItems((cur) => cur.map((it) => (it.entryId && selectedIds.has(it.entryId) ? { ...it, isFavorite: true } : it)));
      } else {
        setItems((cur) => cur.filter((it) => !it.entryId || !selectedIds.has(it.entryId)));
      }
      setSelectedIds(new Set());
      try {
        await apiFetch('/api/photos/batch-flags', {
          method: 'POST',
          body: JSON.stringify({
            entryIds: ids,
            ...(action === 'favorite' ? { isFavorite: true } : {}),
            ...(action === 'archive' ? { isArchived: true } : {}),
            ...(action === 'trash' ? { isDeleted: true } : {}),
          }),
        });
      } catch {
        setItems(prevItems);
      }
    },
    [selectedIds, items]
  );

  const gridTemplate =
    density === 'compact'
      ? 'repeat(auto-fill, minmax(118px, 1fr))'
      : density === 'aspect'
      ? 'repeat(auto-fill, minmax(210px, 1fr))'
      : 'repeat(auto-fill, minmax(168px, 1fr))';

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
      {/* Clean Monochrome Toolbar */}
      <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', justifyContent: 'space-between', gap: 10 }}>
        <div className="c-scroll-row" style={{ gap: 6 }}>
          {(['media', 'photo', 'video'] as const).map((k) => (
            <button
              key={k}
              type="button"
              className={`c-chip ${mediaFilter === k ? 'is-active' : ''}`}
              onClick={() => setMediaFilter(k)}
            >
              {k === 'media' ? 'All Media' : k === 'photo' ? 'Photos' : 'Videos'}
            </button>
          ))}
          {jumpMonth && (
            <button
              type="button"
              className="c-chip is-active"
              onClick={() => setJumpMonth('')}
            >
              <Calendar size={12} />
              <span>{formatMonthLabel(jumpMonth)}</span>
              <X size={12} />
            </button>
          )}
        </div>

        <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
          <select
            aria-label="Sort timeline"
            className="c-select"
            style={{ width: 'auto', minHeight: 34, padding: '4px 10px', fontSize: 'var(--text-xs)' }}
            value={sortOrder}
            onChange={(e) => setSortOrder(e.target.value as SortOrder)}
          >
            <option value="taken_desc">Newest First</option>
            <option value="taken_asc">Oldest First</option>
            <option value="added_desc">Recently Added</option>
          </select>

          <select
            aria-label="Jump to month"
            className="c-select"
            style={{ width: 'auto', minHeight: 34, padding: '4px 10px', fontSize: 'var(--text-xs)' }}
            value={jumpMonth}
            onChange={(e) => setJumpMonth(e.target.value)}
          >
            <option value="">All Dates</option>
            {months.map((m) => (
              <option key={m.month} value={m.month}>
                {formatMonthLabel(m.month)} ({m.count})
              </option>
            ))}
          </select>

          <Button
            variant="ghost"
            size="sm"
            aria-label="Change grid density"
            onClick={() =>
              setDensity((d) => (d === 'comfortable' ? 'compact' : d === 'compact' ? 'aspect' : 'comfortable'))
            }
          >
            <LayoutGrid size={14} />
            <span>{density === 'compact' ? 'Compact' : density === 'aspect' ? 'Ratio' : 'Grid'}</span>
          </Button>

          <Button
            variant="ghost"
            size="sm"
            aria-label="Refresh timeline"
            onClick={() => fetchTimeline({ reset: true, month: jumpMonth })}
          >
            <RefreshCw size={14} />
          </Button>
        </div>
      </div>

      {isOfflineCache && (
        <Card variant="compact" style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 10 }}>
          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 8, fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
            <WifiOff size={14} /> Showing cached timeline metadata while offline.
          </span>
          <StatusPill tone="warn">Offline</StatusPill>
        </Card>
      )}

      {selectedIds.size > 0 && (
        <div className="c-selection-bar" style={{ position: 'sticky', top: 68, zIndex: 24 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Button variant="ghost" size="sm" onClick={() => setSelectedIds(new Set())}>
              <X size={14} />
            </Button>
            <strong style={{ fontSize: 'var(--text-sm)' }}>{selectedIds.size} selected</strong>
          </div>
          <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
            <Button variant="secondary" size="sm" onClick={() => handleBatchAction('favorite')}>
              <Heart size={13} /> Favorite
            </Button>
            {onAddToAlbum && (
              <Button variant="secondary" size="sm" onClick={() => onAddToAlbum(Array.from(selectedIds))}>
                <FolderPlus size={13} /> Add to Album
              </Button>
            )}
            <Button variant="secondary" size="sm" onClick={() => handleBatchAction('archive')}>
              <Archive size={13} /> Archive
            </Button>
            {selectedIds.size === 1 && onShareEntry && (
              <Button
                variant="secondary"
                size="sm"
                onClick={() => {
                  const single = items.find((i) => selectedIds.has(i.entryId || ''));
                  if (single) onShareEntry(single);
                }}
              >
                <Share2 size={13} /> Share
              </Button>
            )}
            <Button variant="danger" size="sm" onClick={() => handleBatchAction('trash')}>
              <Trash2 size={13} /> Trash
            </Button>
          </div>
        </div>
      )}

      {loading ? (
        <div className="c-photo-grid">
          {Array.from({ length: 18 }).map((_, i) => (
            <Skeleton key={i} height={160} />
          ))}
        </div>
      ) : error ? (
        <Card>
          <EmptyState
            icon={<ImageIcon size={28} />}
            title="Unable to load Photos"
            description={error}
            action={
              <Button variant="primary" onClick={() => fetchTimeline({ reset: true, month: jumpMonth })}>
                Retry
              </Button>
            }
          />
        </Card>
      ) : items.length === 0 ? (
        <Card>
          <EmptyState
            icon={<ImageIcon size={28} />}
            title="No photos yet"
            description="Upload encrypted photos or videos or enable Android folder auto-backup to see them in your chronological timeline."
            action={
              onUploadClick ? (
                <Button variant="primary" onClick={onUploadClick}>
                  <Upload size={14} /> Upload Photos
                </Button>
              ) : undefined
            }
          />
        </Card>
      ) : (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 18 }}>
          {sections.map((sec) => (
            <section key={sec.key} className="c-section-defer">
              <div className="c-date-header">
                <span>{sec.label}</span>
                <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                  <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', fontWeight: 500 }}>
                    {sec.items.length}
                  </span>
                  <button
                    type="button"
                    aria-label={`Select all in ${sec.label}`}
                    onClick={() => {
                      setSelectedIds((prev) => {
                        const next = new Set(prev);
                        const ids = sec.items.map((i) => i.entryId).filter(Boolean) as string[];
                        const allIn = ids.every((id) => next.has(id));
                        ids.forEach((id) => (allIn ? next.delete(id) : next.add(id)));
                        return next;
                      });
                    }}
                    style={{
                      background: 'transparent',
                      border: 'none',
                      color: 'var(--muted)',
                      cursor: 'pointer',
                      padding: 2,
                      display: 'inline-flex',
                      alignItems: 'center',
                    }}
                  >
                    <CheckSquare size={14} />
                  </button>
                </div>
              </div>

              <div className="c-photo-grid" style={{ gridTemplateColumns: gridTemplate }}>
                {sec.items.map((entry) => (
                  <PhotoTile
                    key={`${entry.deviceId || 'd'}:${entry.volumeKey}:${entry.entryId}`}
                    entry={entry}
                    vrk={vrk}
                    selected={Boolean(entry.entryId && selectedIds.has(entry.entryId))}
                    selectionMode={selectedIds.size > 0}
                    preserveAspect={density === 'aspect'}
                    onClick={(item) => onOpenViewer(item, items)}
                    onToggleSelect={toggleSelect}
                    onToggleFavorite={(item) => handleToggleFavorite(item)}
                  />
                ))}
              </div>
            </section>
          ))}

          <div ref={sentinelRef} style={{ height: 24, display: 'flex', justifyContent: 'center', alignItems: 'center' }}>
            {loadingMore && <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Loading more photos…</span>}
            {hasMore && !loadingMore && (
              <Button variant="ghost" size="sm" onClick={() => fetchTimeline({ reset: false, cursor: nextCursor, month: jumpMonth })}>
                <Download size={14} /> Load More
              </Button>
            )}
          </div>
        </div>
      )}
    </div>
  );
};
