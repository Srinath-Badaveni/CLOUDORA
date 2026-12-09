import React, { useCallback, useEffect, useState } from 'react';
import { RefreshCw, Shield, Sparkles, Trash2 } from 'lucide-react';
import { BottomSheet } from '../components/BottomSheet';
import { Button } from '../components/Button';
import { Card, StatusPill } from '../components/Card';
import { Skeleton } from '../components/Skeleton';
import { useToast } from '../components/Toast';
import {
  fetchIntelligenceSettings,
  fetchPreferenceProfile,
  resetPreferenceProfile,
  updateIntelligenceSettings,
  updatePreferenceProfile,
  wipeAllIntelligenceData,
} from '../intelligence/clientPreferences';
import { sharedLocalIndexManager } from '../intelligence/localIndexManager';
import { sharedLocalModelRuntime } from '../intelligence/localModelRuntime';
import { IntelligencePrefs, PreferenceProfileDto } from '../types';
import { clearIntelligenceIdbCache, putIdbRecord } from '../utils/localMediaCache';

interface Props {
  onBack: () => void;
}

const COMMON_TIMEZONES = [
  'UTC',
  'Asia/Kolkata',
  'America/New_York',
  'America/Los_Angeles',
  'Europe/London',
  'Europe/Berlin',
  'Asia/Tokyo',
  'Australia/Sydney',
];

export const IntelligenceSettingsPage: React.FC<Props> = ({ onBack }) => {
  const { showToast } = useToast();
  const [settings, setSettings] = useState<IntelligencePrefs | null>(null);
  const [prefs, setPrefs] = useState<PreferenceProfileDto | null>(null);
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [confirmWipe, setConfirmWipe] = useState(false);
  const [interestInput, setInterestInput] = useState('');
  const [modelStatus, setModelStatus] = useState(() => sharedLocalModelRuntime.getStatus());
  const [indexStatus, setIndexStatus] = useState(() => sharedLocalIndexManager.getStatus());

  const load = useCallback(async () => {
    setLoading(true);
    try {
      const [s, p, m] = await Promise.all([
        fetchIntelligenceSettings(),
        fetchPreferenceProfile(),
        sharedLocalModelRuntime.initStatus(),
      ]);
      setSettings(s);
      setPrefs(p);
      setModelStatus(m);
      setIndexStatus(sharedLocalIndexManager.getStatus());
    } catch (err) {
      showToast(err instanceof Error ? err.message : 'Unable to load Intelligence Settings', 'danger');
    } finally {
      setLoading(false);
    }
  }, [showToast]);

  useEffect(() => {
    void load();
  }, [load]);

  const patchSettings = async (patch: Partial<IntelligencePrefs>) => {
    if (!settings) return;
    setSaving(true);
    try {
      const updated = await updateIntelligenceSettings(patch);
      setSettings(updated);
      showToast('Settings saved', 'ok');
    } catch (err) {
      showToast(err instanceof Error ? err.message : 'Save failed', 'danger');
    } finally {
      setSaving(false);
    }
  };

  const handleResetPersonalization = async () => {
    const next = await resetPreferenceProfile();
    setPrefs(next);
    showToast('Learned preferences reset', 'ok');
  };

  const handleWipeAll = async () => {
    await wipeAllIntelligenceData();
    await clearIntelligenceIdbCache();
    setConfirmWipe(false);
    await load();
    showToast('All Personal Intelligence data wiped; core storage untouched.', 'ok');
  };

  if (loading || !settings) {
    return (
      <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
        <Skeleton height={160} />
        <Skeleton height={180} />
      </div>
    );
  }

  const ToggleRow = ({
    label,
    hint,
    checked,
    onChange,
  }: {
    label: string;
    hint: string;
    checked: boolean;
    onChange: (next: boolean) => void;
  }) => (
    <label
      style={{
        display: 'flex',
        justifyContent: 'space-between',
        alignItems: 'center',
        gap: 12,
        padding: '8px 0',
        borderBottom: '1px solid var(--border)',
        cursor: 'pointer',
      }}
    >
      <div>
        <div style={{ fontWeight: 600, fontSize: 'var(--text-sm)' }}>{label}</div>
        <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>{hint}</div>
      </div>
      <input
        type="checkbox"
        checked={checked}
        disabled={saving}
        onChange={(e) => onChange(e.target.checked)}
        style={{ width: 18, height: 18 }}
      />
    </label>
  );

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
          <Sparkles size={18} />
          <h2 style={{ margin: 0, fontSize: 'var(--text-lg)' }}>Personal Intelligence &amp; Privacy</h2>
        </div>
        <Button variant="ghost" size="sm" onClick={onBack}>
          Back to Intelligence
        </Button>
      </div>

      <Card>
        <h3 style={{ marginTop: 0, fontSize: 'var(--text-base)' }}>Core Controls</h3>
        <ToggleRow
          label="Enable Personal Intelligence"
          hint="Turn off to stop briefings, alerts, activity summaries, and trip clustering. Normal Cloudora uploads and browsing remain untouched."
          checked={settings.enabled}
          onChange={(v) => patchSettings({ enabled: v })}
        />
        <ToggleRow
          label="Daily Briefing"
          hint="Generate one morning summary using actual backup and media counts."
          checked={settings.dailyBriefingEnabled}
          onChange={(v) => patchSettings({ dailyBriefingEnabled: v })}
        />
        <ToggleRow
          label="Important Storage & Backup Alerts"
          hint="Alert on repeated failures, expired Google Drive auth, offline Agent queues, or storage approaching capacity."
          checked={settings.importantAlertsEnabled}
          onChange={(v) => patchSettings({ importantAlertsEnabled: v })}
        />
        <ToggleRow
          label="Automatic Memories"
          hint="Build On This Day, Monthly, and Highlight collections from verified timestamps."
          checked={settings.memoriesEnabled}
          onChange={(v) => patchSettings({ memoriesEnabled: v })}
        />
        <ToggleRow
          label="Automatic Trip Detection"
          hint="Group photos and videos into travel periods without fabricating destinations."
          checked={settings.tripsEnabled}
          onChange={(v) => patchSettings({ tripsEnabled: v })}
        />
        <ToggleRow
          label="Location-Based Trip & Search Grouping (Opt-In)"
          hint="Privacy notice: uses only EXIF GPS already decrypted inside your browser/Android device to cluster destinations; GPS coordinates never leave your device unencrypted."
          checked={settings.locationGroupingEnabled}
          onChange={(v) => patchSettings({ locationGroupingEnabled: v })}
        />
        <ToggleRow
          label="Personalization & Preference Learning"
          hint="Adapt relevance using bounded recency-weighted Cloudora interactions (no sensitive inference)."
          checked={settings.personalizationEnabled}
          onChange={(v) => patchSettings({ personalizationEnabled: v })}
        />
        <ToggleRow
          label="On-Device NLP Engine (100% Local)"
          hint="Run typo correction, multi-turn intent resolution, and semantic ranking strictly on this device. Zero external AI APIs."
          checked={settings.onDeviceNlpEnabled !== false}
          onChange={(v) => patchSettings({ onDeviceNlpEnabled: v })}
        />
        <ToggleRow
          label="On-Device Visual Category Analysis"
          hint="Detect scenes (beaches, sunsets, documents, screenshots) locally inside your browser without uploading images."
          checked={settings.localVisualTaggingEnabled !== false}
          onChange={(v) => patchSettings({ localVisualTaggingEnabled: v })}
        />
        <ToggleRow
          label="Local-Only Search Mode"
          hint="Restrict natural-language queries strictly to your local encrypted browser index without server facet queries."
          checked={Boolean(settings.localOnlySearch)}
          onChange={(v) => patchSettings({ localOnlySearch: v })}
        />
        <ToggleRow
          label="Save Local Search History"
          hint="Store recent search queries locally in IndexedDB for quick re-use."
          checked={settings.searchHistoryEnabled !== false}
          onChange={(v) => patchSettings({ searchHistoryEnabled: v })}
        />
      </Card>

      <Card>
        <h3 style={{ marginTop: 0, fontSize: 'var(--text-base)' }}>On-Device Model &amp; Local Index</h3>
        <div style={{ display: 'flex', flexDirection: 'column', gap: 10, fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', flexWrap: 'wrap', gap: 8 }}>
            <span>
              <strong>NLP Runtime:</strong> {modelStatus.modelId} ({modelStatus.version}) · Backend: <code>{modelStatus.backend}</code> ·{' '}
              {modelStatus.lowMemoryDevice ? 'Low-memory mode' : 'Standard memory'}
            </span>
            <Button
              variant="secondary"
              size="sm"
              onClick={async () => {
                await sharedLocalModelRuntime.clearModel();
                setModelStatus(sharedLocalModelRuntime.getStatus());
                showToast('Model cache cleared; deterministic fallback active', 'ok');
              }}
            >
              Unload / Clear Model
            </Button>
          </div>
          <div style={{ display: 'flex', justifyContent: 'space-between', flexWrap: 'wrap', gap: 8 }}>
            <span>
              <strong>Local Index State:</strong> <code>{indexStatus.state}</code> ({indexStatus.indexedEntries}/{indexStatus.totalEntries} items)
              {indexStatus.lastIndexedAt ? ` · Last updated ${new Date(indexStatus.lastIndexedAt).toLocaleString()}` : ''}
            </span>
            <div style={{ display: 'flex', gap: 6 }}>
              <Button
                variant="secondary"
                size="sm"
                onClick={async () => {
                  await putIdbRecord('search_history', 'recent', []);
                  showToast('Search history cleared', 'ok');
                }}
              >
                Clear Search History
              </Button>
              <Button
                variant="secondary"
                size="sm"
                onClick={async () => {
                  const snap = await sharedLocalIndexManager.rebuild([]);
                  setIndexStatus(snap);
                  showToast('Local index reset; open Search to re-index incrementally', 'ok');
                }}
              >
                Rebuild Local Index
              </Button>
            </div>
          </div>
        </div>
      </Card>

      <Card>
        <h3 style={{ marginTop: 0, fontSize: 'var(--text-base)' }}>Schedule &amp; Thresholds</h3>
        <div className="c-grid-2" style={{ gap: 12 }}>
          <label style={{ display: 'flex', flexDirection: 'column', gap: 4, fontSize: 'var(--text-xs)' }}>
            <span>Briefing Time (Local)</span>
            <input
              type="time"
              className="c-input"
              value={settings.briefingTime}
              onChange={(e) => patchSettings({ briefingTime: e.target.value })}
            />
          </label>
          <label style={{ display: 'flex', flexDirection: 'column', gap: 4, fontSize: 'var(--text-xs)' }}>
            <span>Timezone</span>
            <select
              className="c-input"
              value={settings.timezone}
              onChange={(e) => patchSettings({ timezone: e.target.value })}
            >
              {Array.from(new Set([settings.timezone, Intl.DateTimeFormat().resolvedOptions().timeZone, ...COMMON_TIMEZONES])).map(
                (tz) => (
                  <option key={tz} value={tz}>
                    {tz}
                  </option>
                )
              )}
            </select>
          </label>
          <label style={{ display: 'flex', flexDirection: 'column', gap: 4, fontSize: 'var(--text-xs)' }}>
            <span>Quiet Hours Start / End</span>
            <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
              <input
                type="checkbox"
                checked={settings.quietHoursEnabled}
                onChange={(e) => patchSettings({ quietHoursEnabled: e.target.checked })}
              />
              <input
                type="time"
                className="c-input"
                value={settings.quietStart}
                onChange={(e) => patchSettings({ quietStart: e.target.value })}
              />
              <span>to</span>
              <input
                type="time"
                className="c-input"
                value={settings.quietEnd}
                onChange={(e) => patchSettings({ quietEnd: e.target.value })}
              />
            </div>
          </label>
          <label style={{ display: 'flex', flexDirection: 'column', gap: 4, fontSize: 'var(--text-xs)' }}>
            <span>Activity Retention (Days)</span>
            <select
              className="c-input"
              value={settings.activityRetentionDays}
              onChange={(e) => patchSettings({ activityRetentionDays: Number(e.target.value) })}
            >
              <option value={7}>7 days</option>
              <option value={30}>30 days</option>
              <option value={90}>90 days</option>
              <option value={180}>180 days</option>
              <option value={365}>365 days</option>
            </select>
          </label>
          <label style={{ display: 'flex', flexDirection: 'column', gap: 4, fontSize: 'var(--text-xs)' }}>
            <span>Storage Warning Threshold (%)</span>
            <input
              type="number"
              min={50}
              max={94}
              className="c-input"
              value={settings.storageWarnPct}
              onChange={(e) => patchSettings({ storageWarnPct: Number(e.target.value) })}
            />
          </label>
          <label style={{ display: 'flex', flexDirection: 'column', gap: 4, fontSize: 'var(--text-xs)' }}>
            <span>Storage Critical Threshold (%)</span>
            <input
              type="number"
              min={60}
              max={99}
              className="c-input"
              value={settings.storageCriticalPct}
              onChange={(e) => patchSettings({ storageCriticalPct: Number(e.target.value) })}
            />
          </label>
        </div>
      </Card>

      {/* Transparent Learned Preferences */}
      <Card>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 10 }}>
          <div>
            <h3 style={{ margin: 0, fontSize: 'var(--text-base)' }}>Learned Preferences</h3>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              Bounded [-1, 1] scores with 21-day recency half-life. Remove any signal or reset all.
            </div>
          </div>
          <Button variant="secondary" size="sm" onClick={handleResetPersonalization}>
            <RefreshCw size={13} /> Reset Personalization
          </Button>
        </div>

        <form
          onSubmit={async (e) => {
            e.preventDefault();
            if (!interestInput.trim() || !prefs) return;
            const next = await updatePreferenceProfile({
              explicitInterests: [...(prefs.explicitInterests || []), interestInput.trim()],
            });
            setPrefs(next);
            setInterestInput('');
          }}
          style={{ display: 'flex', gap: 8, marginBottom: 12 }}
        >
          <input
            type="text"
            className="c-input"
            placeholder="Add interest (e.g. mountains, travel, concerts)…"
            value={interestInput}
            onChange={(e) => setInterestInput(e.target.value)}
            style={{ minHeight: 34 }}
          />
          <Button type="submit" variant="secondary" size="sm">
            Add
          </Button>
        </form>

        {prefs && (
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
            {(prefs.explicitInterests || []).map((interest) => (
              <button
                key={`int:${interest}`}
                type="button"
                className="c-chip is-active"
                onClick={async () => {
                  const next = await updatePreferenceProfile({
                    explicitInterests: prefs.explicitInterests.filter((x) => x !== interest),
                  });
                  setPrefs(next);
                }}
              >
                Interest: {interest} ×
              </button>
            ))}
            {(['searchCategories', 'memories', 'albums', 'mediaKinds'] as const).flatMap((group) =>
              (prefs[group] || []).slice(0, 8).map((entry) => (
                <button
                  key={`${group}:${entry.key}`}
                  type="button"
                  className="c-chip"
                  onClick={async () => {
                    const next = await updatePreferenceProfile({
                      removeKey: { group, key: entry.key },
                    });
                    setPrefs(next);
                  }}
                >
                  {group}: {entry.key} ({entry.score.toFixed(2)}) ×
                </button>
              ))
            )}
            {prefs.explicitInterests.length === 0 &&
              prefs.searchCategories.length === 0 &&
              prefs.memories.length === 0 &&
              prefs.albums.length === 0 &&
              prefs.mediaKinds.length === 0 && (
                <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                  No learned preferences stored yet.
                </span>
              )}
          </div>
        )}
      </Card>

      {/* Danger Zone */}
      <Card style={{ borderColor: 'var(--danger)' }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 12, flexWrap: 'wrap' }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
            <Shield size={18} style={{ color: 'var(--danger)' }} />
            <div>
              <strong style={{ fontSize: 'var(--text-sm)' }}>Delete All Personal Intelligence Data</strong>
              <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                Deletes activity events, trips, briefings, notifications, local visual tags, and learned preferences. Your photos, videos, albums, and cloud files are NOT affected.
              </div>
            </div>
          </div>
          <Button variant="danger" size="sm" onClick={() => setConfirmWipe(true)}>
            <Trash2 size={14} /> Delete Intelligence Data
          </Button>
        </div>
      </Card>

      <BottomSheet
        open={confirmWipe}
        onClose={() => setConfirmWipe(false)}
        maxWidth={440}
        title="Delete All Intelligence Data?"
      >
        <p style={{ margin: '0 0 16px', fontSize: 'var(--text-sm)', color: 'var(--muted)' }}>
          This permanently clears generated briefings, detected trips, notifications, activity history, learned preferences, and local tag caches. Your encrypted vault and files remain safe.
        </p>
        <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
          <Button variant="ghost" onClick={() => setConfirmWipe(false)}>Cancel</Button>
          <Button variant="danger" onClick={handleWipeAll}>Delete Everything</Button>
        </div>
      </BottomSheet>
    </div>
  );
};
