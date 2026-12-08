import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { ChevronDown, ChevronUp, RotateCcw, Search, SlidersHorizontal, Star, Smartphone } from 'lucide-react';
import { apiFetch } from '../api/client';
import { Button } from '../components/Button';
import { Card } from '../components/Card';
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
  const [filtersOpen, setFiltersOpen] = useState(false);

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

  // Pre-compute normalized search haystacks and per-kind totals once per loaded index
  // so typing in the bottom floating search bar stays instant across all items.
  const { indexedItems, kindCounts } = useMemo(() => {
    const counts = { all: 0, photo: 0, video: 0, document: 0, other: 0 };
    const indexed = allItems.map((item) => {
      const kind = inferSearchMediaKind(item.name, item.mimeCategory, item.mediaKind);
      counts.all += 1;
      counts[kind] += 1;
      const extMatch = (item.name || '').toLowerCase().match(/\.([a-z0-9]{1,8})$/);
      const takenIso = item.takenAt || item.modifiedAt || '';
      let monthText = '';
      if (item.takenAt) {
        const dt = new Date(item.takenAt);
        if (Number.isFinite(dt.getTime())) {
          monthText = dt.toLocaleDateString(undefined, { month: 'long', year: 'numeric' });
        }
      }
      const haystack = [
        item.name || '',
        item.relativePath || '',
        extMatch ? extMatch[1] : '',
        kind,
        item.mimeCategory || '',
        kind === 'document' ? 'doc docs pdf document' : '',
        item.captureMonth || '',
        String(item.captureYear || ''),
        takenIso.slice(0, 10),
        monthText,
        item.isFavorite ? 'favorites favorite' : '',
        item.isScreenshot ? 'screenshot screenshots' : '',
        item.locationLabel || '',
        item.cameraModel || '',
      ]
        .join(' ')
        .toLowerCase();
      const tsMs = takenIso ? new Date(takenIso).getTime() : NaN;
      return { item, kind, tsMs, haystack };
    });
    return { indexedItems: indexed, kindCounts: counts };
  }, [allItems]);

  const filtered = useMemo(() => {
    const tokens = query.trim().toLowerCase().split(/\s+/).filter(Boolean);
    const albumSet = selectedAlbumId ? albumEntryMap[selectedAlbumId] : null;
    const fromMs = fromDate ? new Date(`${fromDate}T00:00:00Z`).getTime() : null;
    const toMs = toDate ? new Date(`${toDate}T23:59:59Z`).getTime() : null;

    const results: FileEntry[] = [];
    for (const row of indexedItems) {
      if (kindFilter !== 'all' && row.kind !== kindFilter) continue;
      if (favOnly && !row.item.isFavorite) continue;
      if (screenshotOnly && !row.item.isScreenshot) continue;
      if (albumSet && (!row.item.entryId || !albumSet.has(row.item.entryId))) continue;
      if (fromMs && Number.isFinite(row.tsMs) && row.tsMs < fromMs) continue;
      if (toMs && Number.isFinite(row.tsMs) && row.tsMs > toMs) continue;
      if (tokens.length > 0 && !tokens.every((tok) => row.haystack.includes(tok))) continue;
      results.push(row.item);
    }
    return results;
  }, [indexedItems, query, kindFilter, favOnly, screenshotOnly, selectedAlbumId, albumEntryMap, fromDate, toDate]);

  const resetFilters = () => {
    setQuery('');
    setKindFilter('all');
    setFavOnly(false);
    setScreenshotOnly(false);
    setSelectedAlbumId('');
    setFromDate('');
    setToDate('');
  };

  const advancedCount =
    (selectedAlbumId ? 1 : 0) + (fromDate ? 1 : 0) + (toDate ? 1 : 0);

  const hasActiveFilters =
    Boolean(query.trim()) ||
    kindFilter !== 'all' ||
    favOnly ||
    screenshotOnly ||
    advancedCount > 0;

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
      {/* Single-Row Optimized Filter Bar (search input lives exclusively in the floating bottom bar) */}
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 10, flexWrap: 'wrap' }}>
        <div className="c-scroll-row" style={{ gap: 6, flex: 1, minWidth: 0, paddingBottom: 2 }}>
          {(
            [
              ['all', 'All'],
              ['photo', 'Photos'],
              ['video', 'Videos'],
              ['document', 'Docs & PDFs'],
              ['other', 'Other'],
            ] as const
          ).map(([k, label]) => {
            const count = kindCounts[k];
            if (k !== 'all' && count === 0 && kindFilter !== k) return null;
            return (
              <button
                key={k}
                type="button"
                className={`c-chip ${kindFilter === k ? 'is-active' : ''}`}
                onClick={() => setKindFilter(k)}
              >
                <span>{label}</span>
                {!loading && <span style={{ opacity: 0.72, fontSize: 11 }}>{count}</span>}
              </button>
            );
          })}
          <button
            type="button"
            className={`c-chip ${favOnly ? 'is-active' : ''}`}
            onClick={() => setFavOnly((f) => !f)}
          >
            <Star size={12} strokeWidth={2} />
            <span>Favorites</span>
          </button>
          <button
            type="button"
            className={`c-chip ${screenshotOnly ? 'is-active' : ''}`}
            onClick={() => setScreenshotOnly((s) => !s)}
          >
            <Smartphone size={12} strokeWidth={2} />
            <span>Screenshots</span>
          </button>
        </div>

        <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexShrink: 0 }}>
          <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', paddingInline: 4 }}>
            {loading ? 'Indexing…' : `${filtered.length} ${filtered.length === 1 ? 'item' : 'items'}`}
          </span>
          <button
            type="button"
            className={`c-chip ${filtersOpen || advancedCount > 0 ? 'is-active' : ''}`}
            aria-expanded={filtersOpen}
            onClick={() => setFiltersOpen((o) => !o)}
          >
            <SlidersHorizontal size={12} strokeWidth={2} />
            <span>{advancedCount > 0 ? `More (${advancedCount})` : 'Date & Album'}</span>
            {filtersOpen ? <ChevronUp size={12} /> : <ChevronDown size={12} />}
          </button>
          {hasActiveFilters && (
            <button
              type="button"
              className="c-chip"
              title="Reset all filters"
              onClick={resetFilters}
              style={{ color: 'var(--accent)' }}
            >
              <RotateCcw size={12} />
              <span>Reset</span>
            </button>
          )}
        </div>
      </div>

      {/* Collapsible Advanced Filters + Quick Date Jumps */}
      {filtersOpen && (
        <Card variant="compact" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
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

          {(years.length > 0 || months.length > 0) && (
            <div className="c-scroll-row" style={{ gap: 6 }}>
              {years.slice(0, 5).map((y) => (
                <button
                  key={y}
                  type="button"
                  className={`c-chip ${query.trim() === String(y) ? 'is-active' : ''}`}
                  onClick={() => setQuery(query.trim() === String(y) ? '' : String(y))}
                >
                  {y}
                </button>
              ))}
              {months.slice(0, 6).map((m) => (
                <button
                  key={m.month}
                  type="button"
                  className={`c-chip ${query.trim() === m.month ? 'is-active' : ''}`}
                  onClick={() => setQuery(query.trim() === m.month ? '' : m.month)}
                >
                  {m.month}
                </button>
              ))}
            </div>
          )}
        </Card>
      )}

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
