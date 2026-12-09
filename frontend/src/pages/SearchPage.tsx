import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { ChevronDown, ChevronUp, Compass, LayoutGrid, List, RotateCcw, Search, SlidersHorizontal, Sparkles, Star, Smartphone } from 'lucide-react';
import { apiFetch } from '../api/client';
import { Button } from '../components/Button';
import { Card, StatusPill } from '../components/Card';
import { EmptyState } from '../components/EmptyState';
import { PhotoTile } from '../components/PhotoTile';
import { Skeleton } from '../components/Skeleton';
import { decryptMetadata } from '../crypto/e2ee';
import { useVault } from '../crypto/vaultContext';
import { fetchTrips, searchIntelligenceFacets, trackIntelligenceActivity } from '../intelligence/clientPreferences';
import { decryptTripMetaList } from '../intelligence/localTripDetector';
import { getOrComputeLocalVisualTags } from '../intelligence/localVisualTagger';
import { itemMatchesVisualCategory, parseNaturalLanguageQuery } from '../intelligence/nlQueryParser';
import { AlbumCollection, DetectedTripDto, FileEntry, TimelineMonthBucket, VisualCategory } from '../types';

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

  const [trips, setTrips] = useState<DetectedTripDto[]>([]);
  const [visualTagMap, setVisualTagMap] = useState<Record<string, VisualCategory[]>>({});
  const [backupFilter, setBackupFilter] = useState<'all' | 'unbacked_only'>('all');
  const [sortMode, setSortMode] = useState<'default' | 'taken_desc' | 'taken_asc' | 'size_desc'>('default');
  const [viewMode, setViewMode] = useState<'grid' | 'timeline'>('grid');
  const [pageSize, setPageSize] = useState(60);
  const [serverItems, setServerItems] = useState<FileEntry[] | null>(null);

  const loadSearchIndex = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const [tlAll, tlDocs, tlOther, colResp, monthsResp, rawTrips] = await Promise.all([
        apiFetch<{ items: FileEntry[] }>('/api/photos/timeline?limit=500&kind=all'),
        apiFetch<{ items: FileEntry[] }>('/api/photos/timeline?limit=200&kind=document').catch(() => ({ items: [] })),
        apiFetch<{ items: FileEntry[] }>('/api/photos/timeline?limit=200&kind=other').catch(() => ({ items: [] })),
        apiFetch<{ albums: AlbumCollection[] }>('/api/photos/collections').catch(() => ({ albums: [] })),
        apiFetch<{ months: TimelineMonthBucket[] }>('/api/photos/timeline/months').catch(() => ({ months: [] })),
        fetchTrips().catch(() => []),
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
      const decTrips = await decryptTripMetaList(rawTrips, vrk);

      setAllItems(decItems);
      setAlbums(resolvedAlbums);
      setMonths(monthsResp.months || []);
      setTrips(decTrips);

      // Compute lightweight on-device visual category heuristics (from dims/filenames + cached thumbs)
      getOrComputeLocalVisualTags(decItems, undefined, 150)
        .then((tags) => setVisualTagMap(tags))
        .catch(() => {});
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

  const parsedNl = useMemo(() => parseNaturalLanguageQuery(query), [query]);

  // Trigger server-backed facet query for unbacked files, on-this-day, or largest-size sorts
  useEffect(() => {
    const needsServerFacets =
      backupFilter === 'unbacked_only' ||
      parsedNl.backupState === 'unbacked_only' ||
      parsedNl.sortBy === 'size_desc' ||
      parsedNl.sortBy === 'uploaded_desc' ||
      Boolean(parsedNl.monthDay);

    if (!needsServerFacets) {
      setServerItems(null);
      return;
    }

    let cancelled = false;
    searchIntelligenceFacets({
      kind: kindFilter !== 'all' ? kindFilter : parsedNl.kind,
      backupState: backupFilter === 'unbacked_only' ? 'unbacked_only' : parsedNl.backupState,
      fromDate: fromDate || parsedNl.fromDate,
      toDate: toDate || parsedNl.toDate,
      year: parsedNl.year,
      monthDay: parsedNl.monthDay,
      isScreenshot: screenshotOnly || parsedNl.isScreenshot,
      isFavorite: favOnly || parsedNl.isFavorite,
      sortBy: sortMode !== 'default' ? sortMode : parsedNl.sortBy || 'taken_desc',
      limit: 200,
    })
      .then(async (res) => {
        if (cancelled) return;
        const dec = await decryptEntries(res.items || []);
        if (!cancelled) setServerItems(dec);
      })
      .catch(() => {
        if (!cancelled) setServerItems(null);
      });

    return () => {
      cancelled = true;
    };
  }, [backupFilter, parsedNl, kindFilter, fromDate, toDate, screenshotOnly, favOnly, sortMode, decryptEntries]);

  useEffect(() => {
    if (!query.trim()) return;
    const t = setTimeout(() => {
      void trackIntelligenceActivity({
        category: 'search',
        action: 'nl_search_executed',
        mediaKind: parsedNl.kind,
        preferenceSignal:
          parsedNl.visualCategories[0]
            ? { group: 'search_categories', key: parsedNl.visualCategories[0], delta: 0.15 }
            : parsedNl.kind
            ? { group: 'media_kinds', key: parsedNl.kind, delta: 0.15 }
            : undefined,
      });
    }, 800);
    return () => clearTimeout(t);
  }, [query, parsedNl.kind, parsedNl.visualCategories]);

  const matchingTrips = useMemo(() => {
    const visibleTrips = trips.filter((t) => t.status !== 'dismissed');
    if (visibleTrips.length === 0) return [];
    if (parsedNl.intent === 'trip') {
      if (parsedNl.isLastTrip) return visibleTrips.slice(0, 1);
      if (parsedNl.locationTerms.length > 0) {
        const hit = visibleTrips.filter((t) =>
          parsedNl.locationTerms.some((term) => `${t.title || ''} ${t.destination || ''}`.toLowerCase().includes(term))
        );
        return hit.length > 0 ? hit : visibleTrips;
      }
      return visibleTrips;
    }
    if (parsedNl.locationTerms.length > 0 || parsedNl.keywords.length > 0) {
      const terms = [...parsedNl.locationTerms, ...parsedNl.keywords];
      return visibleTrips.filter((t) =>
        terms.some((term) => `${t.title || ''} ${t.destination || ''}`.toLowerCase().includes(term))
      );
    }
    return [];
  }, [trips, parsedNl]);

  const filtered = useMemo(() => {
    const albumSet = selectedAlbumId ? albumEntryMap[selectedAlbumId] : null;
    const effectiveFrom = fromDate || parsedNl.fromDate || '';
    const effectiveTo = toDate || parsedNl.toDate || '';
    const fromMs = effectiveFrom ? new Date(`${effectiveFrom}T00:00:00Z`).getTime() : null;
    const toMs = effectiveTo ? new Date(`${effectiveTo}T23:59:59Z`).getTime() : null;
    const effectiveKind = kindFilter !== 'all' ? kindFilter : parsedNl.kind || 'all';
    const wantFav = favOnly || Boolean(parsedNl.isFavorite);
    const wantScreenshot = screenshotOnly || Boolean(parsedNl.isScreenshot);
    const tripEntrySet =
      parsedNl.intent === 'trip' && matchingTrips.length > 0
        ? new Set(matchingTrips.flatMap((t) => t.entryIds || []))
        : null;

    if (serverItems !== null) {
      return serverItems;
    }

    const results: FileEntry[] = [];
    for (const row of indexedItems) {
      if (effectiveKind !== 'all' && row.kind !== effectiveKind) continue;
      if (wantFav && !row.item.isFavorite) continue;
      if (wantScreenshot && !row.item.isScreenshot && !(visualTagMap[row.item.entryId || ''] || []).includes('screenshots')) continue;
      if (albumSet && (!row.item.entryId || !albumSet.has(row.item.entryId))) continue;
      if (tripEntrySet && (!row.item.entryId || !tripEntrySet.has(row.item.entryId))) continue;
      if (fromMs && Number.isFinite(row.tsMs) && row.tsMs < fromMs) continue;
      if (toMs && Number.isFinite(row.tsMs) && row.tsMs > toMs) continue;
      if (parsedNl.monthDay && row.item.captureDay) {
        if (!row.item.captureDay.endsWith(`-${parsedNl.monthDay}`)) continue;
      }
      if (parsedNl.visualCategories.length > 0) {
        const lTags = visualTagMap[row.item.entryId || row.item.relativePath || ''];
        if (!itemMatchesVisualCategory(row.item, parsedNl.visualCategories, lTags)) continue;
      }
      if (parsedNl.locationTerms.length > 0) {
        const hay = `${row.haystack} ${(visualTagMap[row.item.entryId || ''] || []).join(' ')}`;
        const matchesPlace = parsedNl.locationTerms.some((t) => hay.includes(t)) || (tripEntrySet && row.item.entryId && tripEntrySet.has(row.item.entryId));
        if (!matchesPlace) continue;
      }
      if (parsedNl.keywords.length > 0) {
        const lTags = (visualTagMap[row.item.entryId || ''] || []).join(' ');
        const hay = `${row.haystack} ${lTags}`;
        if (!parsedNl.keywords.every((tok) => hay.includes(tok))) continue;
      }
      results.push(row.item);
    }

    const effSort = sortMode !== 'default' ? sortMode : parsedNl.sortBy || 'taken_desc';
    if (effSort === 'size_desc') {
      results.sort((a, b) => Number(b.size || 0) - Number(a.size || 0));
    } else if (effSort === 'taken_asc') {
      results.sort((a, b) => new Date(a.takenAt || a.modifiedAt || 0).getTime() - new Date(b.takenAt || b.modifiedAt || 0).getTime());
    } else {
      results.sort((a, b) => new Date(b.takenAt || b.modifiedAt || 0).getTime() - new Date(a.takenAt || a.modifiedAt || 0).getTime());
    }
    return results;
  }, [
    indexedItems,
    serverItems,
    parsedNl,
    matchingTrips,
    visualTagMap,
    kindFilter,
    favOnly,
    screenshotOnly,
    selectedAlbumId,
    albumEntryMap,
    fromDate,
    toDate,
    sortMode,
  ]);

  const resetFilters = () => {
    setQuery('');
    setKindFilter('all');
    setFavOnly(false);
    setScreenshotOnly(false);
    setSelectedAlbumId('');
    setFromDate('');
    setToDate('');
    setBackupFilter('all');
    setSortMode('default');
    setPageSize(60);
  };

  const advancedCount =
    (selectedAlbumId ? 1 : 0) + (fromDate ? 1 : 0) + (toDate ? 1 : 0) + (backupFilter !== 'all' ? 1 : 0) + (sortMode !== 'default' ? 1 : 0);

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
            className={`c-chip ${backupFilter === 'unbacked_only' ? 'is-active' : ''}`}
            onClick={() => setBackupFilter((b) => (b === 'unbacked_only' ? 'all' : 'unbacked_only'))}
          >
            <span>Not Backed Up</span>
          </button>
          <button
            type="button"
            className="c-chip"
            title="Toggle Grid vs Timeline view"
            onClick={() => setViewMode((m) => (m === 'grid' ? 'timeline' : 'grid'))}
          >
            {viewMode === 'grid' ? <List size={12} /> : <LayoutGrid size={12} />}
            <span>{viewMode === 'grid' ? 'Grid' : 'Timeline'}</span>
          </button>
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
            <select
              aria-label="Sort results"
              className="c-select"
              style={{ width: 'auto', minHeight: 34, padding: '4px 10px', fontSize: 'var(--text-xs)' }}
              value={sortMode}
              onChange={(e) => setSortMode(e.target.value as 'default' | 'taken_desc' | 'taken_asc' | 'size_desc')}
            >
              <option value="default">Smart Sort</option>
              <option value="taken_desc">Newest First</option>
              <option value="taken_asc">Oldest First</option>
              <option value="size_desc">Largest Files</option>
            </select>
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

      {!query.trim() && (
        <div className="c-scroll-row" style={{ gap: 6 }}>
          {[
            'Show me photos from my last trip',
            'Show beach pictures',
            'Find videos from last month',
            'Show my largest videos',
            'Show photos that have not been backed up',
            'Find screenshots from yesterday',
          ].map((preset) => (
            <button key={preset} type="button" className="c-chip" onClick={() => setQuery(preset)}>
              <Sparkles size={11} />
              <span>{preset}</span>
            </button>
          ))}
        </div>
      )}

      {parsedNl.clarification && (
        <Card variant="compact" style={{ display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
          <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>{parsedNl.clarification.message}</span>
          {parsedNl.clarification.suggestions.map((s) => (
            <button key={s} type="button" className="c-chip" onClick={() => setQuery(s)}>
              {s}
            </button>
          ))}
        </Card>
      )}

      {matchingTrips.length > 0 && (
        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 10 }}>
          {matchingTrips.slice(0, 4).map((t) => (
            <Card
              key={t.id}
              variant="compact"
              interactive
              onClick={() => {
                setFromDate(t.startDate.slice(0, 10));
                setToDate(t.endDate.slice(0, 10));
              }}
              style={{ flex: '1 1 220px', cursor: 'pointer' }}
            >
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 6 }}>
                <strong style={{ fontSize: 'var(--text-sm)', display: 'flex', alignItems: 'center', gap: 6 }}>
                  <Compass size={14} /> {t.title || `Trip (${t.startDate.slice(0, 10)})`}
                </strong>
                <StatusPill tone="ok">{t.totalCount} items</StatusPill>
              </div>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginTop: 4 }}>
                {t.startDate.slice(0, 10)} → {t.endDate.slice(0, 10)} · {t.photoCount} photos, {t.videoCount} videos
              </div>
            </Card>
          ))}
        </div>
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
      ) : viewMode === 'timeline' ? (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
          {Array.from(
            filtered.slice(0, pageSize).reduce((map, entry) => {
              const dateKey = (entry.takenAt || entry.modifiedAt || 'Undated').slice(0, 10);
              if (!map.has(dateKey)) map.set(dateKey, []);
              map.get(dateKey)!.push(entry);
              return map;
            }, new Map<string, FileEntry[]>())
          ).map(([dateKey, group]) => (
            <div key={dateKey} style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              <div style={{ fontSize: 'var(--text-xs)', fontWeight: 700, color: 'var(--muted)' }}>
                {dateKey} ({group.length})
              </div>
              <div className="c-photo-grid">
                {group.map((entry) => (
                  <PhotoTile
                    key={`sr-tl:${entry.deviceId || 'd'}:${entry.volumeKey}:${entry.entryId}`}
                    entry={entry}
                    vrk={vrk}
                    selected={false}
                    selectionMode={false}
                    onClick={(item) => onOpenViewer(item, filtered)}
                    onToggleSelect={() => {}}
                  />
                ))}
              </div>
            </div>
          ))}
          {filtered.length > pageSize && (
            <div style={{ display: 'flex', justifyContent: 'center' }}>
              <Button variant="secondary" onClick={() => setPageSize((s) => s + 60)}>
                Load More ({filtered.length - pageSize} remaining)
              </Button>
            </div>
          )}
        </div>
      ) : (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div className="c-photo-grid">
            {filtered.slice(0, pageSize).map((entry) => (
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
          {filtered.length > pageSize && (
            <div style={{ display: 'flex', justifyContent: 'center' }}>
              <Button variant="secondary" onClick={() => setPageSize((s) => s + 60)}>
                Load More ({filtered.length - pageSize} remaining)
              </Button>
            </div>
          )}
        </div>
      )}
    </div>
  );
};
