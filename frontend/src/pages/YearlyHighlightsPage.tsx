import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Calendar,
  Camera,
  ChevronLeft,
  Film,
  Heart,
  MapPin,
  RefreshCw,
  Share2,
  Shield,
  Sparkles,
} from 'lucide-react';
import { apiFetch } from '../api/client';
import { Button } from '../components/Button';
import { Card, StatusPill } from '../components/Card';
import { EmptyState } from '../components/EmptyState';
import { PhotoTile } from '../components/PhotoTile';
import { Skeleton } from '../components/Skeleton';
import { decryptMetadata } from '../crypto/e2ee';
import { useVault } from '../crypto/vaultContext';
import { FileEntry, YearlyHighlightsResponse } from '../types';

interface YearlyHighlightsPageProps {
  initialYear?: number;
  onOpenViewer: (entry: FileEntry, allItems: FileEntry[]) => void;
  onShareEntry?: (entry: FileEntry) => void;
  onBack?: () => void;
}

const MONTH_NAMES = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

export const YearlyHighlightsPage: React.FC<YearlyHighlightsPageProps> = ({
  initialYear,
  onOpenViewer,
  onShareEntry,
  onBack,
}) => {
  const { vrk } = useVault();
  const currentYear = new Date().getUTCFullYear();
  const [selectedYear, setSelectedYear] = useState<number>(
    initialYear && initialYear <= currentYear ? initialYear : currentYear
  );
  const [data, setData] = useState<YearlyHighlightsResponse | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [monthDrill, setMonthDrill] = useState<{ title: string; items: FileEntry[] } | null>(null);
  const [recapMessage, setRecapMessage] = useState<string | null>(null);

  const decryptEntries = useCallback(
    async (list: FileEntry[]): Promise<FileEntry[]> => {
      if (!vrk) return list;
      return Promise.all(
        list.map(async (raw) => {
          if (raw.encryptedMeta && raw.entryId) {
            try {
              const meta = await decryptMetadata(vrk, raw.encryptedMeta, raw.entryId);
              return {
                ...raw,
                name: meta.name || raw.name,
                relativePath: meta.relativePath || raw.relativePath,
                mimeCategory: meta.mimeCategory || raw.mimeCategory,
                size: meta.size || raw.size,
                takenAt: raw.takenAt || meta.takenAt || meta.modifiedAt || raw.modifiedAt,
                modifiedAt: meta.modifiedAt || raw.modifiedAt,
                width: raw.width || meta.width,
                height: meta.height || meta.height,
                durationMs: raw.durationMs ?? meta.durationMs,
                gpsLat: meta.gpsLat,
                gpsLon: meta.gpsLon,
                locationLabel: meta.locationLabel,
                blurDataUrl: meta.blurDataUrl,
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

  const loadHighlights = useCallback(
    async (year: number, refresh = false) => {
      setLoading(true);
      setError(null);
      try {
        const resp = await apiFetch<YearlyHighlightsResponse>(
          `/api/photos/highlights/${year}${refresh ? '?refresh=true' : ''}`
        );
        const monthlyDistribution = await Promise.all(
          (resp.monthlyDistribution || []).map(async (b) => ({
            ...b,
            sampleItems: await decryptEntries(b.sampleItems || []),
          }))
        );
        const [favoriteItems, highlightItems] = await Promise.all([
          decryptEntries(resp.favoriteItems || []),
          decryptEntries(resp.highlightItems || []),
        ]);
        setData({ ...resp, monthlyDistribution, favoriteItems, highlightItems });
      } catch (err) {
        setError(err instanceof Error ? err.message : 'Unable to load yearly highlights');
      } finally {
        setLoading(false);
      }
    },
    [decryptEntries]
  );

  useEffect(() => {
    void loadHighlights(selectedYear, false);
  }, [selectedYear, loadHighlights]);

  const openMonthOrYearTimeline = async (monthStr?: string) => {
    const qs = new URLSearchParams({
      year: String(selectedYear),
      limit: '200',
      kind: 'media',
      ...(monthStr ? { month: monthStr } : {}),
    });
    const resp = await apiFetch<{ items: FileEntry[] }>(`/api/photos/timeline?${qs.toString()}`);
    const dec = await decryptEntries(resp.items || []);
    setMonthDrill({
      title: monthStr ? `${monthStr} Recap` : `${selectedYear} Full Timeline`,
      items: dec,
    });
  };

  // Frequently photographed locations derived strictly from real GPS EXIF data
  const topLocations = useMemo(() => {
    if (!data) return [];
    const pool = [
      ...(data.highlightItems || []),
      ...(data.favoriteItems || []),
      ...(data.monthlyDistribution || []).flatMap((m) => m.sampleItems || []),
    ];
    const seenIds = new Set<string>();
    const counts = new Map<string, { label: string; count: number }>();
    for (const item of pool) {
      if (!item.entryId || seenIds.has(item.entryId)) continue;
      seenIds.add(item.entryId);
      if (item.gpsLat === undefined || item.gpsLon === undefined) continue;
      const key = `${item.gpsLat.toFixed(1)},${item.gpsLon.toFixed(1)}`;
      const cur = counts.get(key) || { label: item.locationLabel || key, count: 0 };
      cur.count++;
      counts.set(key, cur);
    }
    return Array.from(counts.values())
      .sort((a, b) => b.count - a.count)
      .slice(0, 6);
  }, [data]);

  const maxMonthTotal = useMemo(() => {
    if (!data) return 1;
    return Math.max(1, ...(data.monthlyDistribution || []).map((m) => m.total));
  }, [data]);

  const handleShareRecap = async () => {
    if (!data) return;
    const summaryText = [
      data.title,
      `Photos: ${data.totalPhotos} · Videos: ${data.totalVideos} · Active Days: ${data.uniqueDays}`,
      data.mostActiveMonth ? `Most Active Month: ${data.mostActiveMonth.month} (${data.mostActiveMonth.total})` : null,
      data.mostActiveDay ? `Peak Day: ${data.mostActiveDay.date} (${data.mostActiveDay.count})` : null,
    ]
      .filter(Boolean)
      .join('\n');

    if (navigator.share) {
      try {
        await navigator.share({ title: data.title, text: summaryText });
        return;
      } catch {
        // fallback
      }
    }
    if (navigator.clipboard) {
      await navigator.clipboard.writeText(summaryText);
      setRecapMessage('Year recap summary copied to clipboard.');
    }
    if (data.highlightItems?.[0] && onShareEntry) {
      onShareEntry(data.highlightItems[0]);
    }
  };

  if (monthDrill) {
    return (
      <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
          <Button variant="ghost" size="sm" onClick={() => setMonthDrill(null)}>
            <ChevronLeft size={16} /> Back to {selectedYear}
          </Button>
          <h2 style={{ margin: 0, fontSize: 'var(--text-lg)' }}>{monthDrill.title}</h2>
          <StatusPill tone="muted">{monthDrill.items.length}</StatusPill>
        </div>
        <div className="c-photo-grid">
          {monthDrill.items.map((entry) => (
            <PhotoTile
              key={`yd:${entry.deviceId || 'd'}:${entry.volumeKey}:${entry.entryId}`}
              entry={entry}
              vrk={vrk}
              selected={false}
              selectionMode={false}
              onClick={(item) => onOpenViewer(item, monthDrill.items)}
              onToggleSelect={() => {}}
            />
          ))}
        </div>
      </div>
    );
  }

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 20 }}>
      <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', justifyContent: 'space-between', gap: 10 }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
          {onBack && (
            <Button variant="ghost" size="sm" onClick={onBack}>
              <ChevronLeft size={16} />
            </Button>
          )}
          <div>
            <h2 style={{ margin: 0, fontSize: 'var(--text-lg)' }}>
              {data?.title || `${selectedYear} — Your Year in Cloudora`}
            </h2>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              {data?.isIncompleteYear ? 'Year in progress · real database counts only' : 'Complete annual archive'}
            </div>
          </div>
        </div>

        <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
          <select
            aria-label="Select year"
            className="c-select"
            style={{ width: 'auto', minHeight: 34, padding: '4px 10px', fontSize: 'var(--text-xs)' }}
            value={selectedYear}
            onChange={(e) => setSelectedYear(Number(e.target.value))}
          >
            {(data?.availableYears?.length ? data.availableYears : [currentYear]).map((y) => (
              <option key={y} value={y}>
                {y}
              </option>
            ))}
          </select>
          <Button variant="secondary" size="sm" onClick={() => openMonthOrYearTimeline()}>
            <Calendar size={14} /> Full Timeline
          </Button>
          <Button variant="primary" size="sm" onClick={handleShareRecap}>
            <Share2 size={14} /> Share Recap
          </Button>
          <Button variant="ghost" size="sm" onClick={() => loadHighlights(selectedYear, true)}>
            <RefreshCw size={14} />
          </Button>
        </div>
      </div>

      {recapMessage && (
        <Card variant="compact" style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <span style={{ fontSize: 'var(--text-xs)' }}>{recapMessage}</span>
          <Button variant="ghost" size="sm" onClick={() => setRecapMessage(null)}>Dismiss</Button>
        </Card>
      )}

      {loading ? (
        <div className="c-grid-4">
          <Skeleton height={96} />
          <Skeleton height={96} />
          <Skeleton height={96} />
          <Skeleton height={96} />
        </div>
      ) : error ? (
        <Card>
          <EmptyState
            icon={<Sparkles size={28} />}
            title="Unable to load Yearly Highlights"
            description={error}
            action={<Button onClick={() => loadHighlights(selectedYear, false)}>Retry</Button>}
          />
        </Card>
      ) : !data || data.totalItems === 0 ? (
        <Card>
          <EmptyState
            icon={<Camera size={28} />}
            title={`No media recorded for ${selectedYear}`}
            description="Upload or sync photos and videos captured in this year to see monthly distributions and highlights."
          />
        </Card>
      ) : (
        <>
          {/* Stat KPIs */}
          <div className="c-grid-4">
            <Card variant="compact">
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Photographs</div>
              <div className="tabular-nums" style={{ fontSize: 26, fontWeight: 700, marginTop: 4 }}>{data.totalPhotos}</div>
            </Card>
            <Card variant="compact">
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Videos</div>
              <div className="tabular-nums" style={{ fontSize: 26, fontWeight: 700, marginTop: 4 }}>{data.totalVideos}</div>
            </Card>
            <Card variant="compact">
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Unique Active Days</div>
              <div className="tabular-nums" style={{ fontSize: 26, fontWeight: 700, marginTop: 4 }}>{data.uniqueDays}</div>
            </Card>
            <Card variant="compact">
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>Most Active</div>
              <div style={{ fontSize: 16, fontWeight: 700, marginTop: 6 }}>
                {data.mostActiveMonth ? data.mostActiveMonth.month : '—'}
              </div>
              {data.mostActiveDay && (
                <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                  Peak: {data.mostActiveDay.date} ({data.mostActiveDay.count})
                </div>
              )}
            </Card>
          </div>

          {data.excludedPrivateCount > 0 && (
            <Card variant="compact" style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              <Shield size={14} />
              <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                {data.excludedPrivateCount} item(s) from excluded albums/dates are omitted from this recap.
              </span>
            </Card>
          )}

          {/* Monthly Photo & Video Distribution Chart */}
          <Card>
            <h3 style={{ margin: '0 0 14px', fontSize: 'var(--text-base)' }}>Monthly Distribution</h3>
            <div style={{ display: 'grid', gridTemplateColumns: 'repeat(12, minmax(0, 1fr))', gap: 6, alignItems: 'end', height: 140 }}>
              {data.monthlyDistribution.map((b) => {
                const pct = Math.round((b.total / maxMonthTotal) * 100);
                return (
                  <button
                    key={b.month}
                    type="button"
                    disabled={b.total === 0}
                    onClick={() => openMonthOrYearTimeline(b.month)}
                    title={`${b.month}: ${b.photos} photos, ${b.videos} videos`}
                    style={{
                      display: 'flex',
                      flexDirection: 'column',
                      alignItems: 'center',
                      justifyContent: 'flex-end',
                      gap: 6,
                      height: '100%',
                      background: 'transparent',
                      border: 'none',
                      padding: 0,
                      cursor: b.total > 0 ? 'pointer' : 'default',
                      color: 'var(--text)',
                    }}
                  >
                    <span className="tabular-nums" style={{ fontSize: 10, color: 'var(--muted)' }}>
                      {b.total > 0 ? b.total : ''}
                    </span>
                    <div
                      style={{
                        width: '100%',
                        maxWidth: 26,
                        height: `${Math.max(4, pct)}%`,
                        borderRadius: '4px 4px 0 0',
                        background: b.total > 0 ? 'var(--accent)' : 'var(--surface-3)',
                        opacity: b.total > 0 ? 1 : 0.4,
                      }}
                    />
                    <span style={{ fontSize: 11, color: 'var(--muted)' }}>{MONTH_NAMES[b.monthIndex - 1]}</span>
                  </button>
                );
              })}
            </div>
          </Card>

          {/* GPS Top Locations (Only shown if real GPS coordinates exist) */}
          {topLocations.length > 0 && (
            <Card variant="compact">
              <h3 style={{ margin: '0 0 10px', fontSize: 'var(--text-base)', display: 'flex', alignItems: 'center', gap: 6 }}>
                <MapPin size={16} /> Most Photographed Locations
              </h3>
              <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
                {topLocations.map((loc) => (
                  <StatusPill key={loc.label} tone="muted">
                    {loc.label} · {loc.count}
                  </StatusPill>
                ))}
              </div>
            </Card>
          )}

          {/* Visual Highlights Grid */}
          {data.highlightItems.length > 0 && (
            <section style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              <h3 style={{ margin: 0, fontSize: 'var(--text-base)', display: 'flex', alignItems: 'center', gap: 6 }}>
                <Heart size={15} /> Visual Highlights & Favorites
              </h3>
              <div className="c-photo-grid">
                {data.highlightItems.map((entry) => (
                  <PhotoTile
                    key={`yh:${entry.deviceId || 'd'}:${entry.volumeKey}:${entry.entryId}`}
                    entry={entry}
                    vrk={vrk}
                    selected={false}
                    selectionMode={false}
                    onClick={(item) => onOpenViewer(item, data.highlightItems)}
                    onToggleSelect={() => {}}
                  />
                ))}
              </div>
            </section>
          )}

          {/* Monthly Sections */}
          <section style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
            <h3 style={{ margin: 0, fontSize: 'var(--text-base)' }}>Monthly Chapters</h3>
            <div className="c-grid-2">
              {data.monthlyDistribution
                .filter((b) => b.total > 0)
                .map((b) => (
                  <Card
                    key={`chap:${b.month}`}
                    variant="compact"
                    interactive
                    onClick={() => openMonthOrYearTimeline(b.month)}
                    style={{ cursor: 'pointer', display: 'flex', flexDirection: 'column', gap: 10 }}
                  >
                    <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                      <strong>{MONTH_NAMES[b.monthIndex - 1]} {selectedYear}</strong>
                      <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                        {b.photos} photos · {b.videos} videos <Film size={11} style={{ verticalAlign: 'middle' }} />
                      </span>
                    </div>
                    <div style={{ display: 'grid', gridTemplateColumns: 'repeat(4, minmax(0, 1fr))', gap: 4 }}>
                      {b.sampleItems.slice(0, 4).map((sample) => (
                        <PhotoTile
                          key={`smp:${sample.entryId}`}
                          entry={sample}
                          vrk={vrk}
                          selected={false}
                          selectionMode={false}
                          showBackupBadge={false}
                          onClick={(item) => onOpenViewer(item, b.sampleItems)}
                          onToggleSelect={() => {}}
                        />
                      ))}
                    </div>
                  </Card>
                ))}
            </div>
          </section>
        </>
      )}
    </div>
  );
};
