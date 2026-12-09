import { apiFetch } from '../api/client';
import {
  ActivityEventDto,
  DailyBriefingDto,
  DetectedTripDto,
  FileEntry,
  GuardianRecommendation,
  GuardianResponse,
  IntelligenceDashboardResponse,
  IntelligenceNotificationDto,
  IntelligencePrefs,
  PreferenceProfileDto,
} from '../types';
import { getCachedBriefing, putCachedBriefing } from '../utils/localMediaCache';

/* eslint-disable @typescript-eslint/no-explicit-any */

function pad2(n: number): string {
  return String(Math.max(0, Math.trunc(Number(n) || 0))).padStart(2, '0');
}

function adaptPrefs(raw: any): IntelligencePrefs {
  const bHour = Number(raw?.briefingHour ?? 8);
  const bMin = Number(raw?.briefingMinute ?? 0);
  const qStart = Number(raw?.quietHoursStart ?? 22);
  const qEnd = Number(raw?.quietHoursEnd ?? 7);
  return {
    userId: String(raw?.userId || ''),
    enabled: raw?.enabled !== false,
    dailyBriefingEnabled: raw?.briefingEnabled !== undefined ? Boolean(raw.briefingEnabled) : Boolean(raw?.dailyBriefingEnabled ?? true),
    briefingTime: raw?.briefingTime || `${pad2(bHour)}:${pad2(bMin)}`,
    timezone: String(raw?.timezone || 'UTC'),
    quietHoursEnabled: Boolean(raw?.quietHoursEnabled),
    quietStart: raw?.quietStart || `${pad2(qStart)}:00`,
    quietEnd: raw?.quietEnd || `${pad2(qEnd)}:00`,
    importantAlertsEnabled: raw?.importantAlertsEnabled !== false,
    storageWarnPct: Number(raw?.storageWarnPct ?? 80),
    storageCriticalPct: Number(raw?.storageCriticalPct ?? 95),
    memoriesEnabled: raw?.memoriesEnabled !== false,
    tripsEnabled: raw?.tripsEnabled !== false,
    locationGroupingEnabled: Boolean(raw?.locationGroupingEnabled),
    localVisualTaggingEnabled: raw?.localVisualTaggingEnabled !== false,
    onDeviceNlpEnabled: raw?.onDeviceNlpEnabled !== false,
    localOnlySearch: Boolean(raw?.localOnlySearch),
    searchHistoryEnabled: raw?.searchHistoryEnabled !== false,
    personalizationEnabled: raw?.personalizationEnabled !== false,
    activityRetentionDays: Number(raw?.activityRetentionDays ?? 90),
    updatedAt: raw?.updatedAt || undefined,
  };
}

function adaptBriefing(raw: any): DailyBriefingDto | null {
  if (!raw || raw.enabled === false || !raw.headline) return null;
  const st = raw.stats || raw.metrics || {};
  return {
    id: String(raw.id || ''),
    dateKey: String(raw.dateKey || ''),
    timezone: String(raw.timezone || 'UTC'),
    headline: String(raw.headline || ''),
    bullets: Array.isArray(raw.bullets) ? raw.bullets.map(String) : [],
    suggestion: {
      text: String(raw.suggestion?.label || raw.suggestion?.text || 'Review memories'),
      actionRoute: String(raw.suggestion?.actionRoute || 'memories'),
    },
    metrics: {
      photosAdded24h: Number(st.photosAdded24h || 0),
      videosAdded24h: Number(st.videosAdded24h || 0),
      backupsCompleted24h: Number(st.backedUp24h ?? st.backupsCompleted24h ?? 0),
      pendingBackups: Number(st.pendingBackups || 0),
      failedTransfers: Number(st.failedTransfers || 0),
      overallHealth: String(st.guardianStatus || st.overallHealth || 'healthy'),
      onThisDayCount: Number(st.newMemoriesCount ?? st.onThisDayCount ?? 0),
      pendingTripsCount: Number(st.recentTripsCount ?? st.pendingTripsCount ?? 0),
    },
    generatedAt: String(raw.generatedAt || new Date().toISOString()),
  };
}

function adaptNotification(raw: any): IntelligenceNotificationDto {
  return {
    id: String(raw.id || ''),
    type: String(raw.type || raw.category || ''),
    priority: raw.priority || 'INFORMATIONAL',
    title: String(raw.title || ''),
    body: String(raw.message || raw.body || ''),
    actionLabel: String(raw.actionLabel || 'Review'),
    actionRoute: String(raw.actionRoute || 'intelligence'),
    status: raw.dismissedAt ? 'dismissed' : raw.readAt ? 'acknowledged' : 'unread',
    groupCount: Number(raw.groupCount || 1),
    createdAt: String(raw.createdAt || ''),
    expiresAt: raw.expiresAt || null,
  };
}

function adaptGuardian(raw: any): GuardianResponse | null {
  if (!raw) return null;
  const providers = (Array.isArray(raw.providers) ? raw.providers : []).map((p: any) => ({
    provider: String(p.provider || p.id || ''),
    label: String(p.label || p.provider || ''),
    mode: String(p.role || p.mode || 'staging'),
    configured: p.health !== 'disabled' || Boolean(p.enabled) || Number(p.limitBytes || 0) > 0,
    enabled: Boolean(p.enabled),
    disconnected: p.connected === false || p.health === 'disconnected',
    needsReauth: p.authStatus === 'reauth_required' || p.health === 'reauth_required',
    usedBytes: Number(p.usedBytes || 0),
    budgetBytes: Number(p.limitBytes ?? p.budgetBytes ?? 0),
    freeBytes: p.availableBytes !== undefined ? Number(p.availableBytes) : undefined,
    utilizationPct: Number(p.utilizationPct || 0),
    health: (p.health || 'healthy') as any,
    accountCount: p.accountCount,
    activeAccountCount: p.activeAccountCount,
  }));

  const findingsRecs: GuardianRecommendation[] = (Array.isArray(raw.findings) ? raw.findings : []).map((f: any, i: number) => ({
    id: String(f.dedupKey || `finding_${i}`),
    severity: f.priority === 'CRITICAL' ? 'critical' : f.priority === 'IMPORTANT' ? 'warning' : 'info',
    title: String(f.title || 'Storage Finding'),
    detail: String(f.message || ''),
    actionRoute: String(f.actionRoute || 'cloud'),
  }));
  const strRecs: GuardianRecommendation[] = (Array.isArray(raw.recommendations) ? raw.recommendations : []).map((r: any, i: number) =>
    typeof r === 'string'
      ? { id: `rec_${i}`, severity: 'info' as const, title: 'Recommendation', detail: r, actionRoute: 'cloud' }
      : r
  );

  const backlog = raw.backlog || {};
  const devices = raw.devices || {};
  return {
    checkedAt: String(raw.evaluatedAt || raw.checkedAt || new Date().toISOString()),
    overallHealth: (raw.overallStatus || raw.overallHealth || 'healthy') as any,
    thresholds: raw.thresholds || { warnPct: 80, criticalPct: 95 },
    providers,
    queue: {
      pendingCount: Number(backlog.pendingJobs ?? 0),
      retryableFailedCount: Number(backlog.failedJobs ?? 0),
      permanentFailedCount: 0,
      stalledCount: Number(backlog.stalledJobs ?? 0),
      videoFailures24h: 0,
      onlineDeviceCount: Number(devices.online ?? 0),
      totalDeviceCount: Number(devices.total ?? 0),
      lastSuccessfulBackupAt: raw.lastBackupAt || null,
    },
    recommendations: [...findingsRecs, ...strRecs],
  };
}

function adaptActivityItem(r: any): ActivityEventDto {
  return {
    id: String(r.id || ''),
    category: String(r.category || ''),
    action: String(r.action || ''),
    deviceId: r.deviceId || null,
    provider: r.provider || null,
    mediaKind: r.mediaKind || null,
    backupStatus: r.backupStatus || null,
    sizeBytes: Number(r.sizeBytes || 0),
    itemCount: Number(r.count ?? r.itemCount ?? 1),
    status: String(r.status || 'ok'),
    summary: typeof r.summary === 'object' && r.summary ? r.summary : r.detail ? { detail: r.detail } : {},
    occurredAt: String(r.createdAt || r.occurredAt || ''),
  };
}

function adaptPreferenceProfile(raw: any): PreferenceProfileDto {
  const toList = (obj: any) =>
    Object.entries(obj || {}).map(([key, v]: [string, any]) => ({
      key,
      score: Number(v?.score || 0),
      count: Number(v?.count || 0),
    }));
  return {
    disabled: Boolean(raw?.disabled),
    albums: toList(raw?.albumWeights),
    memories: toList(raw?.memoryKindWeights),
    searchCategories: toList(raw?.categoryWeights),
    mediaKinds: [],
    notifications: toList(raw?.notifMuteFactors),
    explicitInterests: Array.isArray(raw?.explicitInterests) ? raw.explicitInterests : [],
    updatedAt: raw?.updatedAt || null,
  };
}

export async function trackIntelligenceActivity(payload: {
  category: string;
  action: string;
  deviceId?: string;
  provider?: string;
  mediaKind?: string;
  backupStatus?: string;
  sizeBytes?: number;
  itemCount?: number;
  status?: string;
  summary?: Record<string, unknown>;
  preferenceSignal?: { group: string; key: string; delta?: number };
}): Promise<void> {
  const body = {
    category: payload.category,
    action: payload.action,
    deviceId: payload.deviceId,
    mediaKind: payload.mediaKind,
    backupStatus: payload.backupStatus,
    sizeBytes: payload.sizeBytes,
    count: payload.itemCount,
    status: payload.status,
    prefGroup: payload.preferenceSignal?.group,
    prefKey: payload.preferenceSignal?.key,
    prefDelta: payload.preferenceSignal?.delta,
  };
  await apiFetch('/api/intelligence/activity/track', {
    method: 'POST',
    body: JSON.stringify(body),
  }).catch(() => {});
}

export async function fetchIntelligenceDashboard(): Promise<IntelligenceDashboardResponse> {
  const raw = await apiFetch<any>('/api/intelligence/dashboard');
  const briefing = adaptBriefing(raw.briefing);
  if (briefing) await putCachedBriefing(briefing);

  const notifications = (Array.isArray(raw.notifications) ? raw.notifications : []).map(adaptNotification);
  const byCategory: Record<string, number> = raw.activitySummary?.byCategory || {};
  const total7d = Object.values(byCategory).reduce((s, n) => s + Number(n || 0), 0);

  return {
    disabled: raw.enabled === false,
    briefing,
    notifications,
    unreadImportantCount: notifications.filter((n: IntelligenceNotificationDto) => n.status === 'unread' && n.priority !== 'INFORMATIONAL').length,
    guardian: adaptGuardian(raw.guardian),
    recentActivity: (Array.isArray(raw.recentActivity) ? raw.recentActivity : []).map(adaptActivityItem),
    activitySummary: {
      total7d,
      byCategory,
      failedCount: Number(raw.activitySummary?.failures24h || 0),
    },
    recentMedia: Array.isArray(raw.recentMedia) ? raw.recentMedia : [],
    trips: Array.isArray(raw.trips) ? raw.trips : [],
    onThisDayCount: Number(raw.memoriesPreview?.onThisDayCount || 0),
    memoriesDisabled: false,
    prefs: adaptPrefs(raw.prefs),
  };
}

export async function fetchBriefingWithOfflineFallback(
  forceRefresh = false
): Promise<{ briefing: DailyBriefingDto | null; fromOfflineCache: boolean; cachedAt?: number }> {
  try {
    const url = forceRefresh ? '/api/intelligence/briefing/refresh' : '/api/intelligence/briefing';
    const raw = await apiFetch<any>(url, { method: forceRefresh ? 'POST' : 'GET' });
    const briefing = adaptBriefing(raw);
    if (briefing) await putCachedBriefing(briefing);
    return { briefing, fromOfflineCache: false };
  } catch (err) {
    const cached = await getCachedBriefing<DailyBriefingDto>();
    if (cached) {
      return { briefing: cached.briefing, fromOfflineCache: true, cachedAt: cached.savedAt };
    }
    throw err;
  }
}

export async function fetchGuardianStatus(): Promise<GuardianResponse> {
  const raw = await apiFetch<any>('/api/intelligence/guardian');
  return adaptGuardian(raw)!;
}

export async function fetchActivityTimeline(params: {
  category?: string;
  mediaKind?: string;
  backupStatus?: string;
  status?: string;
  fromDate?: string;
  toDate?: string;
  limit?: number;
} = {}): Promise<{
  events: ActivityEventDto[];
  summary: { total7d: number; byCategory: Record<string, number>; failedCount: number };
}> {
  const qs = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined && v !== '') qs.set(k, String(v));
  }
  const raw = await apiFetch<any>(`/api/intelligence/activity?${qs.toString()}`);
  const byCategory: Record<string, number> = raw.summary?.byCategory || {};
  const total7d = Object.values(byCategory).reduce((s, n) => s + Number(n || 0), 0);
  return {
    events: (Array.isArray(raw.items) ? raw.items : []).map(adaptActivityItem),
    summary: {
      total7d,
      byCategory,
      failedCount: Number(raw.summary?.failures24h || 0),
    },
  };
}

export async function fetchNotifications(includeDismissed = false): Promise<{
  notifications: IntelligenceNotificationDto[];
  unreadImportantCount: number;
}> {
  const raw = await apiFetch<any>(`/api/intelligence/notifications?includeDismissed=${includeDismissed ? 'true' : 'false'}`);
  const notifications = (Array.isArray(raw.notifications) ? raw.notifications : []).map(adaptNotification);
  return {
    notifications,
    unreadImportantCount: notifications.filter((n: IntelligenceNotificationDto) => n.status === 'unread' && n.priority !== 'INFORMATIONAL').length,
  };
}

export async function interactNotification(
  id: string,
  action: 'acknowledge' | 'dismiss' | 'snooze'
): Promise<void> {
  await apiFetch(`/api/intelligence/notifications/${encodeURIComponent(id)}/interact`, {
    method: 'POST',
    body: JSON.stringify({ action: action === 'dismiss' ? 'dismiss' : 'read' }),
  });
}

export async function fetchTrips(): Promise<DetectedTripDto[]> {
  const res = await apiFetch<{ trips: DetectedTripDto[] }>('/api/intelligence/trips');
  return res.trips || [];
}

export async function syncDetectedTrips(
  trips: Array<Partial<DetectedTripDto> & { id: string }>
): Promise<DetectedTripDto[]> {
  const res = await apiFetch<{ trips: DetectedTripDto[] }>('/api/intelligence/trips/sync', {
    method: 'POST',
    body: JSON.stringify({ trips }),
  });
  return res.trips || [];
}

export async function fetchTripDetail(
  id: string
): Promise<{ trip: DetectedTripDto; items: FileEntry[] }> {
  return apiFetch(`/api/intelligence/trips/${encodeURIComponent(id)}`);
}

export async function updateTripMeta(
  id: string,
  patch: { encryptedTripMeta?: string; status?: 'suggested' | 'confirmed' | 'dismissed' }
): Promise<DetectedTripDto> {
  const res = await apiFetch<{ trip: DetectedTripDto }>(`/api/intelligence/trips/${encodeURIComponent(id)}`, {
    method: 'PATCH',
    body: JSON.stringify(patch),
  });
  return res.trip;
}

export async function mergeTrips(
  tripIds: string[],
  encryptedTripMeta?: string | null
): Promise<DetectedTripDto> {
  const res = await apiFetch<{ trip: DetectedTripDto }>('/api/intelligence/trips/merge', {
    method: 'POST',
    body: JSON.stringify({ tripIds, encryptedTripMeta }),
  });
  return res.trip;
}

export async function splitTrip(
  tripId: string,
  splitAtEntryId: string
): Promise<DetectedTripDto[]> {
  const res = await apiFetch<{ updatedTrip: DetectedTripDto; createdTrip: DetectedTripDto }>(
    `/api/intelligence/trips/${encodeURIComponent(tripId)}/split`,
    {
      method: 'POST',
      body: JSON.stringify({ splitAtEntryId }),
    }
  );
  return [res.updatedTrip, res.createdTrip].filter(Boolean);
}

export async function searchIntelligenceFacets(params: {
  kind?: string;
  backupState?: 'all' | 'unbacked_only' | 'backed_up';
  fromDate?: string;
  toDate?: string;
  year?: number;
  monthDay?: string;
  isScreenshot?: boolean;
  isFavorite?: boolean;
  sortBy?: string;
  limit?: number;
  offset?: number;
}): Promise<{ items: FileEntry[]; total: number; hasMore: boolean }> {
  const qs = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined && v !== '' && v !== false) qs.set(k, String(v));
  }
  return apiFetch(`/api/intelligence/search?${qs.toString()}`);
}

export async function fetchIntelligenceSettings(): Promise<IntelligencePrefs> {
  const raw = await apiFetch<any>('/api/intelligence/settings');
  return adaptPrefs(raw);
}

export async function updateIntelligenceSettings(
  patch: Partial<IntelligencePrefs>
): Promise<IntelligencePrefs> {
  const body: Record<string, unknown> = { ...patch };
  if (patch.dailyBriefingEnabled !== undefined) {
    body.briefingEnabled = patch.dailyBriefingEnabled;
  }
  if (patch.briefingTime) {
    const [hh, mm] = patch.briefingTime.split(':').map(Number);
    if (Number.isFinite(hh)) body.briefingHour = hh;
    if (Number.isFinite(mm)) body.briefingMinute = mm;
  }
  if (patch.quietStart) {
    const [hh] = patch.quietStart.split(':').map(Number);
    if (Number.isFinite(hh)) body.quietHoursStart = hh;
  }
  if (patch.quietEnd) {
    const [hh] = patch.quietEnd.split(':').map(Number);
    if (Number.isFinite(hh)) body.quietHoursEnd = hh;
  }
  const raw = await apiFetch<any>('/api/intelligence/settings', {
    method: 'PATCH',
    body: JSON.stringify(body),
  });
  return adaptPrefs(raw);
}

export async function fetchPreferenceProfile(): Promise<PreferenceProfileDto> {
  const raw = await apiFetch<any>('/api/intelligence/preferences');
  return adaptPreferenceProfile(raw);
}

export async function updatePreferenceProfile(patch: {
  explicitInterests?: string[];
  removeKey?: { group: string; key: string };
}): Promise<PreferenceProfileDto> {
  const groupMap: Record<string, string> = {
    searchCategories: 'category',
    memories: 'memory_kind',
    albums: 'album',
    mediaKinds: 'category',
    notifications: 'notif',
  };
  const body = patch.removeKey
    ? {
        removeKey: {
          group: groupMap[patch.removeKey.group] || patch.removeKey.group,
          key: patch.removeKey.key,
        },
      }
    : patch;
  const raw = await apiFetch<any>('/api/intelligence/preferences', {
    method: 'PATCH',
    body: JSON.stringify(body),
  });
  return adaptPreferenceProfile(raw);
}

export async function resetPreferenceProfile(): Promise<PreferenceProfileDto> {
  const raw = await apiFetch<any>('/api/intelligence/preferences/reset', { method: 'POST' });
  return adaptPreferenceProfile(raw.preferences || raw);
}

export async function wipeAllIntelligenceData(): Promise<void> {
  await apiFetch('/api/intelligence/data', { method: 'DELETE' });
}
