import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Activity,
  AlertTriangle,
  Bell,
  Check,
  CheckCircle2,
  Compass,
  HardDrive,
  MapPin,
  Merge,
  RefreshCw,
  Search,
  Settings,
  ShieldCheck,
  Sparkles,
  Split,
  Sun,
  X,
} from 'lucide-react';
import { apiFetch, formatBytes, formatTime } from '../api/client';
import { BottomSheet } from '../components/BottomSheet';
import { Button } from '../components/Button';
import { Card, StatusPill } from '../components/Card';
import { EmptyState } from '../components/EmptyState';
import { PhotoTile } from '../components/PhotoTile';
import { Skeleton } from '../components/Skeleton';
import { useToast } from '../components/Toast';
import { decryptMetadata } from '../crypto/e2ee';
import { useVault } from '../crypto/vaultContext';
import {
  fetchActivityTimeline,
  fetchBriefingWithOfflineFallback,
  fetchIntelligenceDashboard,
  fetchTripDetail,
  interactNotification,
  mergeTrips,
  splitTrip,
  syncDetectedTrips,
  trackIntelligenceActivity,
  updateTripMeta,
} from '../intelligence/clientPreferences';
import {
  decryptTripMetaList,
  detectAndEncryptTripsLocally,
  encryptTripLabel,
} from '../intelligence/localTripDetector';
import {
  ActivityEventDto,
  DetectedTripDto,
  FileEntry,
  IntelligenceDashboardResponse,
} from '../types';

interface Props {
  online: boolean;
  onNavigateTab: (tab: string) => void;
  onSearchQuery: (query: string) => void;
  onOpenViewer: (entry: FileEntry, allItems: FileEntry[]) => void;
}

export const IntelligencePage: React.FC<Props> = ({
  online,
  onNavigateTab,
  onSearchQuery,
  onOpenViewer,
}) => {
  const { vrk } = useVault();
  const { showToast } = useToast();

  const [dashboard, setDashboard] = useState<IntelligenceDashboardResponse | null>(null);
  const [recentMedia, setRecentMedia] = useState<FileEntry[]>([]);
  const [trips, setTrips] = useState<DetectedTripDto[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [offlineBriefingMeta, setOfflineBriefingMeta] = useState<{ fromCache: boolean; cachedAt?: number }>({
    fromCache: false,
  });

  // Activity filter state
  const [actCategory, setActCategory] = useState('all');
  const [actStatus, setActStatus] = useState('all');
  const [filteredEvents, setFilteredEvents] = useState<ActivityEventDto[] | null>(null);

  // Quick search bar
  const [quickQuery, setQuickQuery] = useState('');

  // Active Trip detail drawer/view
  const [activeTrip, setActiveTrip] = useState<{ trip: DetectedTripDto; items: FileEntry[] } | null>(null);
  const [renameTitle, setRenameTitle] = useState('');
  const [renameDest, setRenameDest] = useState('');
  const [selectedMergeIds, setSelectedMergeIds] = useState<string[]>([]);
  const [syncingTrips, setSyncingTrips] = useState(false);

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
                gpsLat: meta.gpsLat,
                gpsLon: meta.gpsLon,
                locationLabel: meta.locationLabel,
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

  const loadDashboard = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const dash = await fetchIntelligenceDashboard();
      setDashboard(dash);
      setOfflineBriefingMeta({ fromCache: false });

      const decRecent = await decryptEntries(dash.recentMedia || []);
      setRecentMedia(decRecent);

      const decTrips = await decryptTripMetaList(dash.trips || [], vrk);
      setTrips(decTrips);
    } catch (err) {
      // Offline fallback for Daily Briefing
      try {
        const fallback = await fetchBriefingWithOfflineFallback(false);
        if (fallback.briefing) {
          setOfflineBriefingMeta({ fromCache: fallback.fromOfflineCache, cachedAt: fallback.cachedAt });
          setDashboard((prev) =>
            prev
              ? { ...prev, briefing: fallback.briefing }
              : {
                  briefing: fallback.briefing,
                  notifications: [],
                  unreadImportantCount: 0,
                  guardian: null,
                  recentActivity: [],
                  activitySummary: { total7d: 0, byCategory: {}, failedCount: 0 },
                  recentMedia: [],
                  trips: [],
                  onThisDayCount: 0,
                  prefs: {
                    userId: '',
                    enabled: true,
                    dailyBriefingEnabled: true,
                    briefingTime: '08:00',
                    timezone: 'UTC',
                    quietHoursEnabled: false,
                    quietStart: '22:00',
                    quietEnd: '07:00',
                    importantAlertsEnabled: true,
                    storageWarnPct: 80,
                    storageCriticalPct: 95,
                    memoriesEnabled: true,
                    tripsEnabled: true,
                    locationGroupingEnabled: false,
                    personalizationEnabled: true,
                    activityRetentionDays: 90,
                  },
                }
          );
          return;
        }
      } catch {
        // fallback unavailable
      }
      setError(err instanceof Error ? err.message : 'Unable to load Personal Intelligence');
    } finally {
      setLoading(false);
    }
  }, [decryptEntries, vrk]);

  useEffect(() => {
    void loadDashboard();
  }, [loadDashboard]);

  useEffect(() => {
    if (actCategory === 'all' && actStatus === 'all') {
      setFilteredEvents(null);
      return;
    }
    fetchActivityTimeline({
      category: actCategory === 'all' ? undefined : actCategory,
      status: actStatus === 'all' ? undefined : actStatus,
      limit: 50,
    })
      .then((res) => setFilteredEvents(res.events))
      .catch(() => {});
  }, [actCategory, actStatus]);

  const handleRefreshBriefing = async () => {
    try {
      const res = await fetchBriefingWithOfflineFallback(true);
      if (res.briefing) {
        setDashboard((d) => (d ? { ...d, briefing: res.briefing } : d));
        setOfflineBriefingMeta({ fromCache: false });
        showToast('Daily briefing refreshed', 'ok');
      }
    } catch (err) {
      showToast(err instanceof Error ? err.message : 'Failed to refresh briefing', 'danger');
    }
  };

  const handleRunLocalTripScan = async () => {
    setSyncingTrips(true);
    try {
      const tl = await apiFetch<{ items: FileEntry[] }>('/api/photos/timeline?limit=600&kind=media');
      const dec = await decryptEntries(tl.items || []);
      const detected = await detectAndEncryptTripsLocally(dec, vrk, {
        useLocation: Boolean(dashboard?.prefs.locationGroupingEnabled),
      });
      if (detected.length === 0) {
        showToast('No new multi-day or travel clusters detected yet.', 'info');
      } else {
        const synced = await syncDetectedTrips(detected);
        setTrips(await decryptTripMetaList(synced, vrk));
        showToast(`Synced ${synced.length} detected trip(s) zero-knowledge`, 'ok');
      }
    } catch (err) {
      showToast(err instanceof Error ? err.message : 'Trip scan failed', 'danger');
    } finally {
      setSyncingTrips(false);
    }
  };

  const handleOpenTrip = async (trip: DetectedTripDto) => {
    try {
      const detail = await fetchTripDetail(trip.id);
      const decItems = await decryptEntries(detail.items || []);
      const [decTrip] = await decryptTripMetaList([detail.trip], vrk);
      setActiveTrip({ trip: decTrip, items: decItems });
      setRenameTitle(decTrip.title || '');
      setRenameDest(decTrip.destination || '');
      void trackIntelligenceActivity({
        category: 'memory',
        action: 'trip_opened',
        itemCount: decItems.length,
        preferenceSignal: { group: 'memories', key: `trip:${trip.id}`, delta: 0.2 },
      });
    } catch (err) {
      showToast(err instanceof Error ? err.message : 'Failed to open trip gallery', 'danger');
    }
  };

  const handleSaveTripLabel = async () => {
    if (!activeTrip) return;
    if (!vrk) {
      showToast('Unlock your Encryption Vault first to encrypt trip titles.', 'info');
      return;
    }
    try {
      const enc = await encryptTripLabel(vrk, activeTrip.trip.id, renameTitle.trim() || 'My Trip', renameDest.trim());
      const updated = await updateTripMeta(activeTrip.trip.id, {
        encryptedTripMeta: enc,
        status: 'confirmed',
      });
      const [decTrip] = await decryptTripMetaList([updated], vrk);
      setActiveTrip((cur) => (cur ? { ...cur, trip: decTrip } : null));
      setTrips((prev) => prev.map((t) => (t.id === decTrip.id ? decTrip : t)));
      showToast('Trip details saved encrypted', 'ok');
    } catch (err) {
      showToast(err instanceof Error ? err.message : 'Save failed', 'danger');
    }
  };

  const handleMergeSelectedTrips = async () => {
    if (selectedMergeIds.length < 2) return;
    try {
      let encMeta: string | null = null;
      if (vrk) {
        const mergedId = `trip_merged_${Date.now()}`;
        encMeta = await encryptTripLabel(vrk, mergedId, 'Combined Trip', '');
      }
      await mergeTrips(selectedMergeIds, encMeta);
      setSelectedMergeIds([]);
      await loadDashboard();
      showToast('Trips merged', 'ok');
    } catch (err) {
      showToast(err instanceof Error ? err.message : 'Merge failed', 'danger');
    }
  };

  const handleSplitActiveTrip = async () => {
    if (!activeTrip || activeTrip.items.length < 2) return;
    try {
      const mid = Math.floor(activeTrip.items.length / 2);
      const splitEntryId = activeTrip.items[mid]?.entryId || '';
      if (!splitEntryId) return;
      await splitTrip(activeTrip.trip.id, splitEntryId);
      setActiveTrip(null);
      await loadDashboard();
      showToast('Trip split into two periods', 'ok');
    } catch (err) {
      showToast(err instanceof Error ? err.message : 'Split failed', 'danger');
    }
  };

  const handleNotifAction = async (id: string, action: 'acknowledge' | 'dismiss' | 'snooze') => {
    await interactNotification(id, action);
    setDashboard((prev) =>
      prev
        ? {
            ...prev,
            notifications: prev.notifications.filter((n) => n.id !== id),
            unreadImportantCount: Math.max(0, prev.unreadImportantCount - 1),
          }
        : prev
    );
  };

  const displayedEvents = useMemo(
    () => (filteredEvents !== null ? filteredEvents : dashboard?.recentActivity || []),
    [filteredEvents, dashboard]
  );

  if (loading && !dashboard) {
    return (
      <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
        <Skeleton height={130} />
        <Skeleton height={180} />
        <Skeleton height={200} />
      </div>
    );
  }

  if (error && !dashboard) {
    return (
      <Card>
        <EmptyState
          icon={<Sparkles size={28} />}
          title="Personal Intelligence unavailable"
          description={error}
          action={<Button onClick={loadDashboard}>Retry</Button>}
        />
      </Card>
    );
  }

  if (dashboard?.disabled) {
    return (
      <Card>
        <EmptyState
          icon={<ShieldCheck size={28} />}
          title="Personal Intelligence is paused"
          description="Core Cloudora storage, backups, and E2EE continue normally. Re-enable Personal Intelligence anytime in settings."
          action={
            <Button variant="primary" onClick={() => onNavigateTab('intelligence_settings')}>
              <Settings size={15} /> Open Intelligence Settings
            </Button>
          }
        />
      </Card>
    );
  }

  const briefing = dashboard?.briefing;
  const guardian = dashboard?.guardian;
  const visibleTrips = trips.filter((t) => t.status !== 'dismissed');

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 18 }}>
      {/* Header + Quick Natural Language Search */}
      <Card variant="compact" style={{ display: 'flex', flexWrap: 'wrap', gap: 10, alignItems: 'center', justifyContent: 'space-between' }}>
        <form
          onSubmit={(e) => {
            e.preventDefault();
            if (quickQuery.trim()) onSearchQuery(quickQuery.trim());
          }}
          style={{ display: 'flex', flex: '1 1 280px', gap: 8, alignItems: 'center' }}
        >
          <Search size={16} style={{ color: 'var(--muted)', flexShrink: 0 }} />
          <input
            type="search"
            className="c-input"
            placeholder="Ask Cloudora: “Show photos from my last trip”, “Largest videos”, “Not backed up”…"
            value={quickQuery}
            onChange={(e) => setQuickQuery(e.target.value)}
            style={{ minHeight: 36 }}
          />
          <Button type="submit" variant="primary" size="sm">
            Search
          </Button>
        </form>
        <div style={{ display: 'flex', gap: 8 }}>
          <Button variant="ghost" size="sm" onClick={loadDashboard}>
            <RefreshCw size={14} /> Refresh
          </Button>
          <Button variant="secondary" size="sm" onClick={() => onNavigateTab('intelligence_settings')}>
            <Settings size={14} /> Controls
          </Button>
        </div>
      </Card>

      {/* Daily Briefing Card */}
      {briefing && (
        <Card>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', gap: 12, flexWrap: 'wrap' }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
              <Sun size={20} style={{ color: 'var(--accent)' }} />
              <div>
                <h2 style={{ margin: 0, fontSize: 'var(--text-base)' }}>{briefing.headline}</h2>
                <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                  {offlineBriefingMeta.fromCache
                    ? `Offline snapshot saved ${formatTime(new Date(offlineBriefingMeta.cachedAt || Date.now()).toISOString())}`
                    : `${briefing.dateKey} (${briefing.timezone}) · Generated ${formatTime(briefing.generatedAt)}`}
                </div>
              </div>
            </div>
            {online && (
              <Button variant="ghost" size="sm" onClick={handleRefreshBriefing}>
                <RefreshCw size={13} /> Regenerate
              </Button>
            )}
          </div>

          <ul style={{ margin: '12px 0', paddingLeft: 18, display: 'flex', flexDirection: 'column', gap: 4, fontSize: 'var(--text-sm)' }}>
            {briefing.bullets.map((b, i) => (
              <li key={i}>{b}</li>
            ))}
          </ul>

          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 10, flexWrap: 'wrap', borderTop: '1px solid var(--border)', paddingTop: 10 }}>
            <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              Suggestion: <strong style={{ color: 'var(--text)' }}>{briefing.suggestion.text}</strong>
            </span>
            <Button variant="secondary" size="sm" onClick={() => onNavigateTab(briefing.suggestion.actionRoute || 'memories')}>
              Open
            </Button>
          </div>
        </Card>
      )}

      {/* Important Notifications */}
      {(dashboard?.notifications?.length || 0) > 0 && (
        <section style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Bell size={16} />
            <h3 style={{ margin: 0, fontSize: 'var(--text-base)' }}>Important Notifications</h3>
            <StatusPill tone="warn">{dashboard?.notifications.length}</StatusPill>
          </div>
          <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
            {dashboard?.notifications.map((n) => (
              <Card key={n.id} variant="compact" style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 12, flexWrap: 'wrap' }}>
                <div style={{ flex: '1 1 240px' }}>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 4 }}>
                    <StatusPill tone={n.priority === 'CRITICAL' ? 'danger' : n.priority === 'IMPORTANT' ? 'warn' : 'muted'}>
                      {n.priority}
                    </StatusPill>
                    <strong style={{ fontSize: 'var(--text-sm)' }}>{n.title}</strong>
                    {n.groupCount > 1 && <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>×{n.groupCount}</span>}
                  </div>
                  <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>{n.body}</div>
                </div>
                <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
                  <Button variant="secondary" size="sm" onClick={() => onNavigateTab(n.actionRoute)}>
                    {n.actionLabel || 'Review'}
                  </Button>
                  <Button variant="ghost" size="sm" onClick={() => handleNotifAction(n.id, 'snooze')}>
                    Snooze
                  </Button>
                  <Button variant="ghost" size="sm" aria-label="Dismiss alert" onClick={() => handleNotifAction(n.id, 'dismiss')}>
                    <X size={14} />
                  </Button>
                </div>
              </Card>
            ))}
          </div>
        </section>
      )}

      {/* Storage Guardian */}
      {guardian && (
        <Card>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 10, flexWrap: 'wrap', marginBottom: 12 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              <HardDrive size={18} />
              <h3 style={{ margin: 0, fontSize: 'var(--text-base)' }}>Storage Guardian</h3>
              <StatusPill
                tone={
                  guardian.overallHealth === 'critical'
                    ? 'danger'
                    : guardian.overallHealth === 'warning'
                    ? 'warn'
                    : 'ok'
                }
                dot
              >
                {guardian.overallHealth}
              </StatusPill>
            </div>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              Devices online: {guardian.queue.onlineDeviceCount}/{guardian.queue.totalDeviceCount} · Pending backups: {guardian.queue.pendingCount} · Failed: {guardian.queue.permanentFailedCount + guardian.queue.retryableFailedCount}
            </div>
          </div>

          <div className="c-grid-3" style={{ gap: 10 }}>
            {guardian.providers
              .filter((p) => p.configured)
              .map((p) => {
                const tone =
                  p.health === 'critical' || p.health === 'reauth_required'
                    ? 'danger'
                    : p.health === 'warning' || p.health === 'disconnected'
                    ? 'warn'
                    : 'ok';
                return (
                  <Card key={p.provider} variant="compact">
                    <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                      <strong style={{ fontSize: 'var(--text-sm)' }}>{p.label}</strong>
                      <StatusPill tone={tone}>{p.health}</StatusPill>
                    </div>
                    <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', marginTop: 6 }}>
                      {p.budgetBytes > 0
                        ? `${formatBytes(p.usedBytes)} / ${formatBytes(p.budgetBytes)} (${p.utilizationPct}%)`
                        : `${formatBytes(p.usedBytes)} used`}
                      {p.accountCount ? ` · ${p.activeAccountCount}/${p.accountCount} accounts` : ''}
                    </div>
                  </Card>
                );
              })}
          </div>

          {guardian.recommendations.length > 0 && (
            <div style={{ marginTop: 12, display: 'flex', flexDirection: 'column', gap: 6 }}>
              {guardian.recommendations.map((rec) => (
                <div
                  key={rec.id}
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    gap: 10,
                    padding: '8px 10px',
                    borderRadius: 'var(--radius-control)',
                    background: 'var(--surface-2)',
                    fontSize: 'var(--text-xs)',
                  }}
                >
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                    {rec.severity === 'info' ? <CheckCircle2 size={14} /> : <AlertTriangle size={14} />}
                    <span>
                      <strong>{rec.title}:</strong> {rec.detail}
                    </span>
                  </div>
                  <Button variant="ghost" size="sm" onClick={() => onNavigateTab(rec.actionRoute)}>
                    Fix
                  </Button>
                </div>
              ))}
            </div>
          )}
        </Card>
      )}

      {/* Automatic Trip Detection */}
      <section style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Compass size={18} />
            <h3 style={{ margin: 0, fontSize: 'var(--text-base)' }}>Detected Trips</h3>
            <StatusPill tone="muted">{visibleTrips.length}</StatusPill>
          </div>
          <div style={{ display: 'flex', gap: 8 }}>
            {selectedMergeIds.length >= 2 && (
              <Button variant="secondary" size="sm" onClick={handleMergeSelectedTrips}>
                <Merge size={14} /> Merge ({selectedMergeIds.length})
              </Button>
            )}
            <Button variant="secondary" size="sm" disabled={syncingTrips} onClick={handleRunLocalTripScan}>
              <MapPin size={14} /> {syncingTrips ? 'Scanning…' : 'Scan Device Trips'}
            </Button>
          </div>
        </div>

        {visibleTrips.length === 0 ? (
          <Card variant="compact">
            <div style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>
              No trips clustered yet. Use “Scan Device Trips” when your encryption vault is unlocked to cluster travel periods privately on-device.
            </div>
          </Card>
        ) : (
          <div className="c-grid-3" style={{ gap: 10 }}>
            {visibleTrips.map((trip) => {
              const mergeSelected = selectedMergeIds.includes(trip.id);
              return (
                <Card key={trip.id} variant="compact" interactive style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                  <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', gap: 8 }}>
                    <div onClick={() => handleOpenTrip(trip)} style={{ cursor: 'pointer', flex: 1 }}>
                      <div style={{ fontWeight: 700, fontSize: 'var(--text-sm)' }}>
                        {trip.title || `Trip (${trip.startDate.slice(0, 10)})`}
                      </div>
                      <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                        {trip.startDate.slice(0, 10)} → {trip.endDate.slice(0, 10)} · {trip.photoCount} photos, {trip.videoCount} videos
                      </div>
                    </div>
                    <StatusPill tone={trip.status === 'confirmed' ? 'ok' : 'muted'}>
                      {trip.status === 'confirmed' ? 'Confirmed' : `${Math.round(trip.confidence * 100)}%`}
                    </StatusPill>
                  </div>
                  <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 6 }}>
                    <Button variant="secondary" size="sm" onClick={() => handleOpenTrip(trip)}>
                      Open Gallery
                    </Button>
                    <div style={{ display: 'flex', gap: 4 }}>
                      <Button
                        variant={mergeSelected ? 'primary' : 'ghost'}
                        size="sm"
                        onClick={() =>
                          setSelectedMergeIds((cur) =>
                            cur.includes(trip.id) ? cur.filter((x) => x !== trip.id) : [...cur, trip.id]
                          )
                        }
                      >
                        {mergeSelected ? 'Selected' : 'Merge'}
                      </Button>
                      <Button
                        variant="ghost"
                        size="sm"
                        onClick={async () => {
                          await updateTripMeta(trip.id, { status: 'dismissed' });
                          setTrips((prev) => prev.filter((x) => x.id !== trip.id));
                        }}
                      >
                        Hide
                      </Button>
                    </div>
                  </div>
                </Card>
              );
            })}
          </div>
        )}
      </section>

      {/* Recent Media Preview */}
      {recentMedia.length > 0 && (
        <section style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <h3 style={{ margin: 0, fontSize: 'var(--text-base)' }}>Recently Added Photos &amp; Videos</h3>
            <Button variant="ghost" size="sm" onClick={() => onNavigateTab('memories')}>
              View Memories ({dashboard?.onThisDayCount || 0} On This Day)
            </Button>
          </div>
          <div className="c-photo-grid">
            {recentMedia.slice(0, 8).map((entry) => (
              <PhotoTile
                key={`int-rec:${entry.deviceId || 'd'}:${entry.volumeKey}:${entry.entryId}`}
                entry={entry}
                vrk={vrk}
                selected={false}
                selectionMode={false}
                onClick={(item) => onOpenViewer(item, recentMedia)}
                onToggleSelect={() => {}}
              />
            ))}
          </div>
        </section>
      )}

      {/* Chronological Activity Timeline */}
      <Card>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 10, marginBottom: 12 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Activity size={18} />
            <h3 style={{ margin: 0, fontSize: 'var(--text-base)' }}>Cloudora Activity Intelligence</h3>
            <StatusPill tone="muted">{dashboard?.activitySummary?.total7d || 0} (7d)</StatusPill>
          </div>
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
            <select
              aria-label="Filter category"
              className="c-input"
              style={{ width: 'auto', minHeight: 32, padding: '4px 10px', fontSize: 'var(--text-xs)' }}
              value={actCategory}
              onChange={(e) => setActCategory(e.target.value)}
            >
              <option value="all">All Categories</option>
              <option value="upload">Uploads</option>
              <option value="backup">Backups</option>
              <option value="search">Searches</option>
              <option value="memory">Memories</option>
              <option value="album">Albums</option>
              <option value="provider">Providers</option>
              <option value="deletion">Deletions</option>
              <option value="restoration">Restorations</option>
            </select>
            <select
              aria-label="Filter status"
              className="c-input"
              style={{ width: 'auto', minHeight: 32, padding: '4px 10px', fontSize: 'var(--text-xs)' }}
              value={actStatus}
              onChange={(e) => setActStatus(e.target.value)}
            >
              <option value="all">Any Status</option>
              <option value="ok">Completed</option>
              <option value="failed">Failed</option>
            </select>
          </div>
        </div>

        {displayedEvents.length === 0 ? (
          <div style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>
            No matching Cloudora activity events recorded yet.
          </div>
        ) : (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
            {displayedEvents.slice(0, 20).map((ev) => (
              <div
                key={ev.id}
                style={{
                  display: 'flex',
                  justifyContent: 'space-between',
                  alignItems: 'center',
                  gap: 10,
                  padding: '6px 0',
                  borderBottom: '1px solid var(--border)',
                  fontSize: 'var(--text-xs)',
                }}
              >
                <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                  <StatusPill tone={ev.status === 'failed' ? 'danger' : 'muted'}>{ev.category}</StatusPill>
                  <span>
                    <code>{ev.action}</code>
                    {ev.provider ? ` · ${ev.provider}` : ''}
                    {ev.itemCount > 1 ? ` · ${ev.itemCount} items` : ''}
                    {ev.sizeBytes > 0 ? ` · ${formatBytes(ev.sizeBytes)}` : ''}
                  </span>
                </div>
                <span className="tabular-nums" style={{ color: 'var(--muted)' }}>
                  {formatTime(ev.occurredAt)}
                </span>
              </div>
            ))}
          </div>
        )}
      </Card>

      {/* Trip Detail & Correction Modal */}
      <BottomSheet
        open={Boolean(activeTrip)}
        onClose={() => setActiveTrip(null)}
        maxWidth={760}
        title={activeTrip?.trip.title || 'Trip Gallery'}
      >
        {activeTrip && (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
              <input
                type="text"
                className="c-input"
                placeholder="Trip title (encrypted with your Vault Key)"
                value={renameTitle}
                onChange={(e) => setRenameTitle(e.target.value)}
                style={{ flex: '1 1 200px', minHeight: 34 }}
              />
              <input
                type="text"
                className="c-input"
                placeholder="Destination (optional)"
                value={renameDest}
                onChange={(e) => setRenameDest(e.target.value)}
                style={{ flex: '1 1 140px', minHeight: 34 }}
              />
              <Button variant="primary" size="sm" onClick={handleSaveTripLabel}>
                <Check size={14} /> Save &amp; Confirm
              </Button>
              {activeTrip.items.length >= 2 && (
                <Button variant="secondary" size="sm" onClick={handleSplitActiveTrip}>
                  <Split size={14} /> Split Trip
                </Button>
              )}
            </div>

            <div className="c-photo-grid">
              {activeTrip.items.map((entry) => (
                <PhotoTile
                  key={`tr:${entry.deviceId || 'd'}:${entry.volumeKey}:${entry.entryId}`}
                  entry={entry}
                  vrk={vrk}
                  selected={false}
                  selectionMode={false}
                  onClick={(item) => onOpenViewer(item, activeTrip.items)}
                  onToggleSelect={() => {}}
                />
              ))}
            </div>
          </div>
        )}
      </BottomSheet>
    </div>
  );
};
