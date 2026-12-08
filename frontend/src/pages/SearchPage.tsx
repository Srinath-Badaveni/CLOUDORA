import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { RotateCcw, Search, SlidersHorizontal, X } from 'lucide-react';
import { apiFetch } from '../api/client';
import { Button } from '../components/Button';
import { Card, StatusPill } from '../components/Card';
import { EmptyState } from '../components/EmptyState';
import { PhotoTile } from '../components/PhotoTile';
import { Skeleton } from '../components/Skeleton';
import { decryptMetadata } from '../crypto/e2ee';
import { useVault } from '../crypto/vaultContext';
import { AlbumCollection, FileEntry, TimelineMonthBucket } from '../types';

interface SearchPageProps {
  onOpenViewer: (entry: FileEntry, allItems: FileEntry[]) => void;
  externalQuery?: string;
  onExternalQueryChange?: (next: string) => void;
}

export const SearchPage: React.FC<SearchPageProps> = ({
  onOpenViewer,
  externalQuery,
  onExternalQueryChange,
}) => {
  const { vrk } = useVault();
  const [localQuery, setLocalQuery] = useState('');
  const query = externalQuery !== undefined ? externalQuery : localQuery;
  const setQuery = (next: string) => {
    setLocalQuery(next);
    onExternalQueryChange?.(next);
  };
  const [kindFilter, setKindFilter] = useState<'all' | 'photo' | 'video' | 'document' | 'other'>('all');
  const [favOnly, setFavOnly] = useState(false);
  const [screenshotOnly, setScreenshotOnly] = useState(false);
  const [selectedAlbumId, setSelectedAlbumId] = useState('');
  const [fromDate, setFromDate] = useState('');
  const [toDate, setToDate] = useState('');

  const [allItems, setAllItems] = useState<FileEntry[]>([]);
  const [albums, setAlbums] = useState<AlbumCollection[]>([]);
  const [albumEntryMap, setAlbumEntryMap] = useState<Record<string, Set<string>>>({});
  const [months, setMonths] = useState<TimelineMonthBucket[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const inferSearchMediaKind = (name?: string, mimeCategory?: string, rawKind?: FileEntry['mediaKind']): 'photo' | 'video' | 'document' | 'other' => {
    const mc = String(mimeCategory || '').toLowerCase();
    const n = String(name || '').toLowerCase();
    if (mc === 'image' || mc === 'photo' || /\.(jpe?g|png|webp|gif|heic|heif|avif|bmp|svg|dng|raw)$/.test(n)) return 'photo';
    if (mc === 'video' || /\.(mp4|mkv|webm|mov|avi|3gp|m4v)$/.test(n)) return 'video';
    if (
      mc === 'pdf' ||
      mc === 'text' ||
      mc === 'document' ||
      mc === 'spreadsheet' ||
      /\.(pdf|doc|docx|odt|rtf|txt|md|csv|xlsx|xls|ods|ppt|pptx|odp|json|xml|log|yaml|yml|html|htm|ini|conf)$/.test(n)
    ) {
      return 'document';
    }
    return rawKind || 'other';
  };

  const decryptEntries = useCallback(
    async (list: FileEntry[]): Promise<FileEntry[]> => {
      if (!vrk) return list;
      return Promise.all(
        list.map(async (raw) => {
          if (raw.encryptedMeta && raw.entryId) {
            try {
              const meta = await decryptMetadata(vrk, raw.encryptedMeta, raw.entryId);
              const nextName = meta.name || raw.name;
              const nextCat = meta.mimeCategory || raw.mimeCategory;
              return {
                ...raw,
                name: nextName,
                relativePath: meta.relativePath || raw.relativePath,
                mimeCategory: nextCat,
                mediaKind: inferSearchMediaKind(nextName, nextCat, raw.mediaKind),
                size: meta.size || raw.size,
                takenAt: raw.takenAt || meta.takenAt || meta.modifiedAt || raw.modifiedAt,
                modifiedAt: meta.modifiedAt || raw.modifiedAt,
                width: raw.width || meta.width,
                height: raw.height || meta.height,
                durationMs: raw.durationMs ?? meta.durationMs,
                cameraMake: meta.cameraMake,
                cameraModel: meta.cameraModel,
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
    },
    [vrk]
  );

  const loadSearchIndex = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const [tlAll, tlDocs, tlOther, colResp, monthsResp] = await Promise.all([
        apiFetch<{ items: FileEntry[] }>('/api/photos/timeline?limit=500&kind=all'),
        apiFetch<{ items: FileEntry[] }>('/api/photos/timeline?limit=200&kind=document').catch(() => ({ items: [] })),
        apiFetch<{ items: FileEntry[] }>('/api/photos/timeline?limit=200&kind=other').catch(() => ({ items: [] })),
        apiFetch<{ albums: AlbumCollection[] }>('/api/photos/collections').catch(() => ({ albums: [] })),
        apiFetch<{ months: TimelineMonthBucket[] }>('/api/photos/timeline/months').catch(() => ({ months: [] })),
      ]);

      const mergedMap = new Map<string, FileEntry>();
      for (const item of [...(tlAll.items || []), ...(tlDocs.items || []), ...(tlOther.items || [])]) {
        const k = `${item.deviceId || 'd'}:${item.volumeKey}:${item.entryId || item.relativePath}`;
        if (!mergedMap.has(k)) mergedMap.set(k, item);
      }

      const decItems = await decryptEntries(Array.from(mergedMap.values()));
      const resolvedAlbums = await Promise.all(
        (colResp.albums || []).map(async (a) => {
          if (vrk && a.encryptedTitle) {
            try {
              const m = await decryptMetadata(vrk, a.encryptedTitle, `album:${a.id}`);
              if (m.name) return { ...a, title: m.name };
            } catch {
              // ignore
            }
          }
          return { ...a, title: a.title || 'Album' };
        })
      );

      setAllItems(decItems);
      setAlbums(resolvedAlbums);
      setMonths(monthsResp.months || []);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Unable to load search index');
    } finally {
      setLoading(false);
    }
  }, [decryptEntries, vrk]);

  useEffect(() => {
    void loadSearchIndex();
  }, [loadSearchIndex]);

  useEffect(() => {
    if (!selectedAlbumId || albumEntryMap[selectedAlbumId]) return;
    apiFetch<{ items: FileEntry[] }>(`/api/photos/collections/${encodeURIComponent(selectedAlbumId)}/items`)
      .then((resp) => {
        const set = new Set((resp.items || []).map((i) => i.entryId || '').filter(Boolean));
        setAlbumEntryMap((prev) => ({ ...prev, [selectedAlbumId]: set }));
      })
      .catch(() => {});
  }, [selectedAlbumId, albumEntryMap]);

  const years = useMemo(() => {
    return Array.from(new Set(months.map((m) => m.year))).sort((a, b) => b - a);
  }, [months]);

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase();
    const albumSet = selectedAlbumId ? albumEntryMap[selectedAlbumId] : null;
    const fromMs = fromDate ? new Date(`${fromDate}T00:00:00Z`).getTime() : null;
    const toMs = toDate ? new Date(`${toDate}T23:59:59Z`).getTime() : null;

    return allItems.filter((item) => {
      if (kindFilter !== 'all' && item.mediaKind !== kindFilter) return false;
      if (favOnly && !item.isFavorite) return false;
      if (screenshotOnly && !item.isScreenshot) return false;
      if (albumSet && (!item.entryId || !albumSet.has(item.entryId))) return false;

      const tsMs = new Date(item.takenAt || item.modifiedAt).getTime();
      if (fromMs && Number.isFinite(tsMs) && tsMs < fromMs) return false;
      if (toMs && Number.isFinite(tsMs) && tsMs > toMs) return false;

      if (!q) return true;
      const extMatch = (item.name || '').toLowerCase().match(/\.([a-z0-9]{1,8})$/);
      const hay = [
        item.name || '',
        item.relativePath || '',
        extMatch ? extMatch[1] : '',
        item.mediaKind || '',
        item.mimeCategory || '',
        item.mediaKind === 'document' ? 'doc docs pdf document' : '',
        item.captureMonth || '',
        String(item.captureYear || ''),
        item.takenAt ? item.takenAt.slice(0, 10) : '',
        item.takenAt ? new Date(item.takenAt).toLocaleDateString(undefined, { month: 'long', year: 'numeric' }) : '',
        item.isFavorite ? 'favorites favorite' : '',
        item.isScreenshot ? 'screenshot screenshots' : '',
        item.locationLabel || '',
        item.cameraModel || '',
      ]
        .join(' ')
        .toLowerCase();
      return hay.includes(q);
    });
  }, [allItems, query, kindFilter, favOnly, screenshotOnly, selectedAlbumId, albumEntryMap, fromDate, toDate]);

  const resetFilters = () => {
    setQuery('');
    setKindFilter('all');
    setFavOnly(false);
    setScreenshotOnly(false);
    setSelectedAlbumId('');
    setFromDate('');
    setToDate('');
  };

  const hasActiveFilters =
    Boolean(query.trim()) ||
    kindFilter !== 'all' ||
    favOnly ||
    screenshotOnly ||
    Boolean(selectedAlbumId) ||
    Boolean(fromDate) ||
    Boolean(toDate);

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      {/* Search Bar (hidden on mobile when Dynamic Island search bar is synced) */}
      <div className={`c-search ${externalQuery !== undefined ? 'c-search--hide-mobile' : ''}`}>
        <Search size={16} className="c-search__icon" />
        <input
          className="c-input c-search__input"
          placeholder="Search photos, PDFs, docs, videos, 2026-08, favorites…"
          value={query}
          onChange={(e) => setQuery(e.target.value)}
        />
        {query && (
          <button type="button" className="c-search__clear" aria-label="Clear search" onClick={() => setQuery('')}>
            <X size={14} />
          </button>
        )}
      </div>

      {/* Combinable Filters */}
      <Card variant="compact" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: 8 }}>
          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6, fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
            <SlidersHorizontal size={13} /> Combinable Filters
          </span>
          {hasActiveFilters && (
            <Button variant="ghost" size="sm" onClick={resetFilters}>
              <RotateCcw size={13} /> Reset Filters
            </Button>
          )}
        </div>

        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, alignItems: 'center' }}>
          {(['all', 'photo', 'video', 'document', 'other'] as const).map((k) => (
            <button
              key={k}
              type="button"
              className={`c-chip ${kindFilter === k ? 'is-active' : ''}`}
              onClick={() => setKindFilter(k)}
            >
              {k === 'all'
                ? 'All Types'
                : k === 'photo'
                ? 'Photos'
                : k === 'video'
                ? 'Videos'
                : k === 'document'
                ? 'Docs & PDFs'
                : 'Other Files'}
            </button>
          ))}
          <button
            type="button"
            className={`c-chip ${favOnly ? 'is-active' : ''}`}
            onClick={() => setFavOnly((f) => !f)}
          >
            Favorites
          </button>
          <button
            type="button"
            className={`c-chip ${screenshotOnly ? 'is-active' : ''}`}
            onClick={() => setScreenshotOnly((s) => !s)}
          >
            Screenshots
          </button>
        </div>

        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
          {albums.length > 0 && (
            <select
              aria-label="Filter by album"
              className="c-select"
              style={{ width: 'auto', minHeight: 34, padding: '4px 10px', fontSize: 'var(--text-xs)' }}
              value={selectedAlbumId}
              onChange={(e) => setSelectedAlbumId(e.target.value)}
            >
              <option value="">All Albums</option>
              {albums.map((a) => (
                <option key={a.id} value={a.id}>
                  {a.title} ({a.mediaCount})
                </option>
              ))}
            </select>
          )}
          <input
            type="date"
            aria-label="From date"
            className="c-input"
            style={{ width: 'auto', minHeight: 34, padding: '4px 10px', fontSize: 'var(--text-xs)' }}
            value={fromDate}
            onChange={(e) => setFromDate(e.target.value)}
          />
          <span style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>to</span>
          <input
            type="date"
            aria-label="To date"
            className="c-input"
            style={{ width: 'auto', minHeight: 34, padding: '4px 10px', fontSize: 'var(--text-xs)' }}
            value={toDate}
            onChange={(e) => setToDate(e.target.value)}
          />
        </div>
      </Card>

      {/* Instant Suggestions */}
      {!query && (
        <div className="c-scroll-row" style={{ gap: 6 }}>
          {years.slice(0, 5).map((y) => (
            <button key={y} type="button" className="c-chip" onClick={() => setQuery(String(y))}>
              {y}
            </button>
          ))}
          {months.slice(0, 4).map((m) => (
            <button key={m.month} type="button" className="c-chip" onClick={() => setQuery(m.month)}>
              {m.month}
            </button>
          ))}
          {albums.slice(0, 4).map((a) => (
            <button key={a.id} type="button" className="c-chip" onClick={() => setSelectedAlbumId(a.id)}>
              Album: {a.title}
            </button>
          ))}
        </div>
      )}

      {/* Results Header */}
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
          {filtered.length} matching item{filtered.length === 1 ? '' : 's'}
        </span>
        {selectedAlbumId && <StatusPill tone="muted">Filtered by album</StatusPill>}
      </div>

      {loading ? (
        <div className="c-photo-grid">
          {Array.from({ length: 12 }).map((_, i) => (
            <Skeleton key={i} height={150} />
          ))}
        </div>
      ) : error ? (
        <Card>
          <EmptyState
            icon={<Search size={28} />}
            title="Search unavailable"
            description={error}
            action={<Button onClick={loadSearchIndex}>Retry</Button>}
          />
        </Card>
      ) : filtered.length === 0 ? (
        <Card>
          <EmptyState
            icon={<Search size={28} />}
            title="No matching media"
            description="Try a different filename, month (YYYY-MM), year, or reset your active filters."
            action={
              hasActiveFilters ? (
                <Button variant="secondary" onClick={resetFilters}>
                  Reset Filters
                </Button>
              ) : undefined
            }
          />
        </Card>
      ) : (
        <div className="c-photo-grid">
          {filtered.map((entry) => (
            <PhotoTile
              key={`sr:${entry.deviceId || 'd'}:${entry.volumeKey}:${entry.entryId}`}
              entry={entry}
              vrk={vrk}
              selected={false}
              selectionMode={false}
              onClick={(item) => onOpenViewer(item, filtered)}
              onToggleSelect={() => {}}
            />
          ))}
        </div>
      )}
    </div>
  );
};
