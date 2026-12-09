import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  ChevronLeft,
  Clock,
  EyeOff,
  Heart,
  MapPin,
  RefreshCw,
  Settings2,
  Share2,
  Sparkles,
  Upload,
} from 'lucide-react';
import { apiFetch } from '../api/client';
import { Button } from '../components/Button';
import { Card, StatusPill } from '../components/Card';
import { EmptyState } from '../components/EmptyState';
import { PhotoTile } from '../components/PhotoTile';
import { Skeleton } from '../components/Skeleton';
import { decryptMetadata } from '../crypto/e2ee';
import { useVault } from '../crypto/vaultContext';
import { decryptTripMetaList } from '../intelligence/localTripDetector';
import { trackIntelligenceActivity } from '../intelligence/clientPreferences';
import { AlbumCollection, DetectedTripDto, FileEntry, MemoriesResponse, MemoryGroup } from '../types';

interface MemoriesPageProps {
  onOpenViewer: (entry: FileEntry, allItems: FileEntry[]) => void;
  onOpenHighlights: (year?: number) => void;
  onShareEntry?: (entry: FileEntry) => void;
}

export const MemoriesPage: React.FC<MemoriesPageProps> = ({
  onOpenViewer,
  onOpenHighlights,
  onShareEntry,
}) => {
  const { vrk } = useVault();
  const [data, setData] = useState<MemoriesResponse | null>(null);
  const [albums, setAlbums] = useState<AlbumCollection[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [activeGroup, setActiveGroup] = useState<MemoryGroup | null>(null);
  const [controlsOpen, setControlsOpen] = useState(false);
  const [excludeDateInput, setExcludeDateInput] = useState('');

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
    },
    [vrk]
  );

  const loadMemories = useCallback(
    async (forceRefresh = false) => {
      setLoading(true);
      setError(null);
      try {
        const [memResp, colResp] = await Promise.all([
          forceRefresh
            ? apiFetch<MemoriesResponse>('/api/photos/memories/refresh', { method: 'POST', body: '{}' })
            : apiFetch<MemoriesResponse>('/api/photos/memories'),
          apiFetch<{ albums: AlbumCollection[] }>('/api/photos/collections').catch(() => ({ albums: [] })),
        ]);

        const onThisDay = await Promise.all(
          (memResp.onThisDay || []).map(async (g) => {
            const decItems = await decryptEntries(g.items || []);
            return { ...g, items: decItems, coverItem: decItems[0] || g.coverItem };
          })
        );
        const monthly = await Promise.all(
          (memResp.monthly || []).map(async (g) => {
            const decSamples = await decryptEntries(g.sampleItems || []);
            return { ...g, sampleItems: decSamples, items: decSamples, coverItem: decSamples[0] || g.coverItem };
          })
        );
        const recentHighlights = await decryptEntries(memResp.recentHighlights || []);
        const decTrips: DetectedTripDto[] = await decryptTripMetaList(memResp.trips || [], vrk);

        setData({ ...memResp, onThisDay, monthly, recentHighlights, trips: decTrips });
        setAlbums(colResp.albums || []);
      } catch (err) {
        setError(err instanceof Error ? err.message : 'Unable to load Memories');
      } finally {
        setLoading(false);
      }
    },
    [decryptEntries]
  );

  useEffect(() => {
    loadMemories(false);
  }, [loadMemories]);

  // C. Client-side deterministic Travel Memories ONLY from real EXIF GPS metadata (never fabricated)
  const travelMemories = useMemo<MemoryGroup[]>(() => {
    if (!data || data.disabled) return [];
    const pool = [
      ...data.recentHighlights,
      ...data.monthly.flatMap((m) => m.sampleItems || []),
      ...data.onThisDay.flatMap((o) => o.items || []),
    ];
    const hiddenSet = new Set(data.prefs?.hiddenMemoryIds || []);
    const favSet = new Set(data.prefs?.favoriteMemoryIds || []);
    const seenIds = new Set<string>();
    const clusters = new Map<string, { label: string; items: FileEntry[] }>();

    for (const item of pool) {
      if (!item.entryId || seenIds.has(item.entryId)) continue;
      seenIds.add(item.entryId);
      if (item.gpsLat === undefined || item.gpsLon === undefined) continue;
      const cellKey = `${item.gpsLat.toFixed(1)},${item.gpsLon.toFixed(1)}`;
      const id = `travel:${cellKey}`;
      if (hiddenSet.has(id)) continue;
      if (!clusters.has(id)) {
        clusters.set(id, {
          label: item.locationLabel || `${item.gpsLat.toFixed(2)}, ${item.gpsLon.toFixed(2)}`,
          items: [],
        });
      }
      clusters.get(id)!.items.push(item);
    }

    return Array.from(clusters.entries())
      .filter(([, v]) => v.items.length >= 2)
      .map(([id, v]) => ({
        id,
        kind: 'travel' as const,
        title: v.label,
        subtitle: `${v.items.length} geotagged photos`,
        count: v.items.length,
        isFavorite: favSet.has(id),
        coverItem: v.items[0],
        items: v.items,
      }));
  }, [data]);

  const updatePrefs = async (patch: Record<string, unknown>) => {
    await apiFetch('/api/photos/memories/prefs', {
      method: 'PATCH',
      body: JSON.stringify(patch),
    });
    await loadMemories(false);
  };

  const openMonthlyFull = async (monthKey: string, group: MemoryGroup) => {
    void trackIntelligenceActivity({
      category: 'memory',
      action: 'memory_opened',
      preferenceSignal: { group: 'memories', key: group.id, delta: 0.2 },
    });
    const resp = await apiFetch<{ items: FileEntry[] }>(
      `/api/photos/timeline?month=${encodeURIComponent(monthKey)}&limit=150&kind=media`
    );
    const dec = await decryptEntries(resp.items || []);
    setActiveGroup({ ...group, items: dec });
  };

  if (activeGroup) {
    const items = activeGroup.items || activeGroup.sampleItems || [];
    return (
      <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
        <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', justifyContent: 'space-between', gap: 10 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Button variant="ghost" size="sm" onClick={() => setActiveGroup(null)}>
              <ChevronLeft size={16} /> Back to Memories
            </Button>
            <h2 style={{ margin: 0, fontSize: 'var(--text-lg)' }}>{activeGroup.title}</h2>
            <StatusPill tone="muted">{items.length}</StatusPill>
          </div>
          <div style={{ display: 'flex', gap: 8 }}>
            <Button
              variant="secondary"
              size="sm"
              onClick={() =>
                updatePrefs(
                  activeGroup.isFavorite
                    ? { unfavoriteMemoryId: activeGroup.id }
                    : { favoriteMemoryId: activeGroup.id }
                ).then(() => setActiveGroup((g) => (g ? { ...g, isFavorite: !g.isFavorite } : null)))
              }
            >
              <Heart size={13} fill={activeGroup.isFavorite ? 'currentColor' : 'none'} />
              {activeGroup.isFavorite ? 'Favorited' : 'Favorite Memory'}
            </Button>
            {items[0] && onShareEntry && (
              <Button variant="secondary" size="sm" onClick={() => onShareEntry(items[0])}>
                <Share2 size={13} /> Share Highlight
              </Button>
            )}
            <Button
              variant="ghost"
              size="sm"
              onClick={() =>
                updatePrefs({ hideMemoryId: activeGroup.id }).then(() => setActiveGroup(null))
              }
            >
              <EyeOff size={13} /> Hide
            </Button>
          </div>
        </div>

        <div className="c-photo-grid">
          {items.map((entry) => (
            <PhotoTile
              key={`${entry.deviceId || 'd'}:${entry.volumeKey}:${entry.entryId}`}
              entry={entry}
              vrk={vrk}
              selected={false}
              selectionMode={false}
              onClick={(item) => onOpenViewer(item, items)}
              onToggleSelect={() => {}}
            />
          ))}
        </div>
      </div>
    );
  }

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 22 }}>
      <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', justifyContent: 'space-between', gap: 10 }}>
        <div>
          <h2 style={{ margin: 0, fontSize: 'var(--text-lg)' }}>Memories</h2>
          <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
            Deterministic highlights from capture dates, monthly bursts, and GPS locations
          </div>
        </div>
        <div style={{ display: 'flex', gap: 8 }}>
          <Button variant="primary" size="sm" onClick={() => onOpenHighlights(new Date().getFullYear())}>
            <Sparkles size={14} /> Year in Cloudora
          </Button>
          <Button variant="secondary" size="sm" onClick={() => setControlsOpen((c) => !c)}>
            <Settings2 size={14} /> Controls
          </Button>
          <Button variant="ghost" size="sm" onClick={() => loadMemories(true)}>
            <RefreshCw size={14} />
          </Button>
        </div>
      </div>

      {controlsOpen && data && (
        <Card variant="compact" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: 10 }}>
            <div>
              <div style={{ fontWeight: 600, fontSize: 'var(--text-sm)' }}>Memory Controls</div>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                Disable memories or exclude specific dates (`YYYY-MM-DD` / `YYYY-MM`) and albums.
              </div>
            </div>
            <Button
              variant={data.disabled ? 'primary' : 'danger'}
              size="sm"
              onClick={() => updatePrefs({ disabled: !data.disabled })}
            >
              {data.disabled ? 'Enable Memories' : 'Disable Memories'}
            </Button>
          </div>

          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
            <input
              className="c-input"
              style={{ width: 200, minHeight: 34, padding: '4px 10px' }}
              placeholder="Exclude date YYYY-MM-DD or YYYY-MM"
              value={excludeDateInput}
              onChange={(e) => setExcludeDateInput(e.target.value)}
            />
            <Button
              variant="secondary"
              size="sm"
              disabled={!excludeDateInput.trim()}
              onClick={() => {
                const nextDates = Array.from(new Set([...(data.prefs?.excludedDates || []), excludeDateInput.trim()]));
                setExcludeDateInput('');
                void updatePrefs({ excludedDates: nextDates });
              }}
            >
              Exclude Date
            </Button>
          </div>

          {albums.length > 0 && (
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
              {albums.map((a) => {
                const excluded = (data.prefs?.excludedCollectionIds || []).includes(a.id) || a.isExcludedFromMemories;
                return (
                  <button
                    key={a.id}
                    type="button"
                    className={`c-chip ${excluded ? 'is-active' : ''}`}
                    onClick={() => {
                      const cur = new Set(data.prefs?.excludedCollectionIds || []);
                      if (cur.has(a.id)) cur.delete(a.id);
                      else cur.add(a.id);
                      void updatePrefs({ excludedCollectionIds: Array.from(cur) });
                    }}
                  >
                    {excluded ? `Excluded: ${a.title}` : `Exclude Album: ${a.title}`}
                  </button>
                );
              })}
            </div>
          )}
        </Card>
      )}

      {loading ? (
        <div className="c-grid-4">
          <Skeleton height={180} />
          <Skeleton height={180} />
          <Skeleton height={180} />
        </div>
      ) : error ? (
        <Card>
          <EmptyState
            icon={<Clock size={28} />}
            title="Unable to load Memories"
            description={error}
            action={<Button onClick={() => loadMemories(false)}>Retry</Button>}
          />
        </Card>
      ) : data?.disabled ? (
        <Card>
          <EmptyState
            icon={<EyeOff size={28} />}
            title="Memories are turned off"
            description="Re-enable Memories anytime in Memory Controls above."
            action={<Button variant="primary" onClick={() => updatePrefs({ disabled: false })}>Turn On Memories</Button>}
          />
        </Card>
      ) : (
        <>
          {/* A. On This Day */}
          <section style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
            <h3 style={{ margin: 0, fontSize: 'var(--text-base)' }}>On This Day ({data?.monthDay})</h3>
            {(!data || data.onThisDay.length === 0) ? (
              <Card variant="compact">
                <div style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>
                  No photos from previous years on today’s date yet. As your library spans multiple years, On This Day cards appear here.
                </div>
              </Card>
            ) : (
              <div className="c-scroll-row" style={{ gap: 12, paddingBottom: 4 }}>
                {data.onThisDay.map((m) => (
                  <Card
                    key={m.id}
                    variant="compact"
                    interactive
                    onClick={() => setActiveGroup(m)}
                    style={{ width: 220, flexShrink: 0, padding: 0, overflow: 'hidden', cursor: 'pointer' }}
                  >
                    <div style={{ aspectRatio: '4 / 3', background: 'var(--surface-2)' }}>
                      {m.coverItem && (
                        <PhotoTile
                          entry={m.coverItem}
                          vrk={vrk}
                          selected={false}
                          selectionMode={false}
                          showBackupBadge={false}
                          onClick={() => setActiveGroup(m)}
                          onToggleSelect={() => {}}
                        />
                      )}
                    </div>
                    <div style={{ padding: '10px 12px', display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                      <div>
                        <div style={{ fontWeight: 700, fontSize: 'var(--text-sm)' }}>{m.title}</div>
                        <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                          {m.year} · {m.count} items
                        </div>
                      </div>
                      {m.isFavorite && <Heart size={14} fill="currentColor" />}
                    </div>
                  </Card>
                ))}
              </div>
            )}
          </section>

          {/* C. Trip & Travel Memories (detected trips + optional EXIF GPS clusters) */}
          {(travelMemories.length > 0 || (data?.trips && data.trips.length > 0)) && (
            <section style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              <h3 style={{ margin: 0, fontSize: 'var(--text-base)', display: 'flex', alignItems: 'center', gap: 6 }}>
                <MapPin size={16} /> Trips &amp; Travel
              </h3>
              <div className="c-media-grid">
                {(data?.trips || []).map((t) => (
                  <Card
                    key={`trip-mem:${t.id}`}
                    variant="compact"
                    interactive
                    onClick={async () => {
                      const entrySet = new Set(t.entryIds || []);
                      const allPool = [
                        ...(data?.recentHighlights || []),
                        ...(data?.monthly || []).flatMap((m) => m.sampleItems || []),
                      ].filter((x) => x.entryId && entrySet.has(x.entryId));
                      setActiveGroup({
                        id: `trip:${t.id}`,
                        kind: 'travel',
                        title: t.title || `Trip (${t.startDate.slice(0, 10)})`,
                        subtitle: `${t.startDate.slice(0, 10)} → ${t.endDate.slice(0, 10)} · ${t.totalCount} items`,
                        count: t.totalCount,
                        coverItem: allPool[0] || null,
                        items: allPool,
                      });
                    }}
                    style={{ padding: 12, cursor: 'pointer' }}
                  >
                    <div style={{ fontWeight: 600, fontSize: 'var(--text-sm)' }}>
                      {t.title || `Trip · ${t.startDate.slice(0, 10)}`}
                    </div>
                    <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginTop: 4 }}>
                      {t.startDate.slice(0, 10)} → {t.endDate.slice(0, 10)} · {t.photoCount} photos, {t.videoCount} videos
                    </div>
                  </Card>
                ))}
                {travelMemories.map((m) => (
                  <Card
                    key={m.id}
                    variant="compact"
                    interactive
                    onClick={() => setActiveGroup(m)}
                    style={{ padding: 0, overflow: 'hidden', cursor: 'pointer' }}
                  >
                    <div style={{ aspectRatio: '4 / 3', background: 'var(--surface-2)' }}>
                      {m.coverItem && (
                        <PhotoTile
                          entry={m.coverItem}
                          vrk={vrk}
                          selected={false}
                          selectionMode={false}
                          showBackupBadge={false}
                          onClick={() => setActiveGroup(m)}
                          onToggleSelect={() => {}}
                        />
                      )}
                    </div>
                    <div style={{ padding: '10px 12px' }}>
                      <div style={{ fontWeight: 600, fontSize: 'var(--text-sm)' }}>{m.title}</div>
                      <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>{m.subtitle}</div>
                    </div>
                  </Card>
                ))}
              </div>
            </section>
          )}

          {/* B. Monthly Memories */}
          <section style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
            <h3 style={{ margin: 0, fontSize: 'var(--text-base)' }}>Monthly Memories</h3>
            {(!data || data.monthly.length === 0) ? (
              <Card variant="compact">
                <div style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>No monthly collections yet.</div>
              </Card>
            ) : (
              <div className="c-media-grid">
                {data.monthly.map((m) => (
                  <Card
                    key={m.id}
                    variant="compact"
                    interactive
                    onClick={() => openMonthlyFull(m.month || m.title, m)}
                    style={{ padding: 0, overflow: 'hidden', cursor: 'pointer' }}
                  >
                    <div style={{ aspectRatio: '4 / 3', background: 'var(--surface-2)' }}>
                      {m.coverItem && (
                        <PhotoTile
                          entry={m.coverItem}
                          vrk={vrk}
                          selected={false}
                          selectionMode={false}
                          showBackupBadge={false}
                          onClick={() => openMonthlyFull(m.month || m.title, m)}
                          onToggleSelect={() => {}}
                        />
                      )}
                    </div>
                    <div style={{ padding: '10px 12px', display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                      <div>
                        <div style={{ fontWeight: 600, fontSize: 'var(--text-sm)' }}>{m.title}</div>
                        <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                          {m.photoCount || 0} photos · {m.videoCount || 0} videos
                        </div>
                      </div>
                      {m.isFavorite && <Heart size={14} fill="currentColor" />}
                    </div>
                  </Card>
                ))}
              </div>
            )}
          </section>

          {/* D. Recent Highlights (distinct upload chronology) */}
          {data && data.recentHighlights.length > 0 && (
            <section style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              <h3 style={{ margin: 0, fontSize: 'var(--text-base)', display: 'flex', alignItems: 'center', gap: 6 }}>
                <Upload size={16} /> Recent Upload Highlights
              </h3>
              <div className="c-photo-grid">
                {data.recentHighlights.slice(0, 12).map((entry) => (
                  <PhotoTile
                    key={`rec:${entry.deviceId || 'd'}:${entry.volumeKey}:${entry.entryId}`}
                    entry={entry}
                    vrk={vrk}
                    selected={false}
                    selectionMode={false}
                    onClick={(item) => onOpenViewer(item, data.recentHighlights)}
                    onToggleSelect={() => {}}
                  />
                ))}
              </div>
            </section>
          )}
        </>
      )}
    </div>
  );
};
