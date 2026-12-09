import { col } from '../../db/mongo.js';
import { getIntelligencePrefs } from './prefsService.js';

const MAX_SCORE = 1.0;
const MIN_SCORE = -1.0;
const HALF_LIFE_DAYS = 21;

function decayFactor(lastUpdated) {
  if (!lastUpdated) return 1;
  const ageDays = Math.max(0, (Date.now() - new Date(lastUpdated).getTime()) / 86_400_000);
  return Math.pow(0.5, ageDays / HALF_LIFE_DAYS);
}

function clampScore(v) {
  if (!Number.isFinite(v)) return 0;
  return Math.round(Math.max(MIN_SCORE, Math.min(MAX_SCORE, v)) * 1000) / 1000;
}

function decayMap(raw = {}, lastUpdated = null) {
  const factor = decayFactor(lastUpdated);
  const out = {};
  for (const [k, obj] of Object.entries(raw || {})) {
    const score = typeof obj === 'number' ? obj : Number(obj?.score || 0);
    const count = typeof obj === 'number' ? 1 : Number(obj?.count || 0);
    const decayed = clampScore(score * factor);
    if (Math.abs(decayed) > 0.005 || count > 0) {
      out[k] = { score: decayed, count };
    }
  }
  return out;
}

function normalizeBucket(raw = {}) {
  const out = {};
  for (const [k, obj] of Object.entries(raw || {})) {
    out[k] = {
      score: clampScore(Number(obj?.score || 0)),
      count: Math.max(0, Math.trunc(Number(obj?.count || 0))),
    };
  }
  return out;
}

/**
 * Retrieves learned preference scores with recency decay applied.
 * Requires >= 2 interactions on any signal before surface ranking changes.
 */
export async function getUserPreferences(userId) {
  const uid = String(userId);
  const c = await col('preference_scores');
  const doc = await c.findOne({ user_id: uid });
  if (!doc) {
    return {
      categoryWeights: {},
      albumWeights: {},
      memoryKindWeights: {},
      notifMuteFactors: {},
      explicitInterests: [],
      updatedAt: null,
    };
  }
  return {
    categoryWeights: decayMap(doc.category_weights, doc.updated_at),
    albumWeights: decayMap(doc.album_weights, doc.updated_at),
    memoryKindWeights: decayMap(doc.memory_kind_weights, doc.updated_at),
    notifMuteFactors: decayMap(doc.notif_mute_factors, doc.updated_at),
    explicitInterests: Array.isArray(doc.explicit_interests) ? doc.explicit_interests : [],
    updatedAt: doc.updated_at ? new Date(doc.updated_at).toISOString() : null,
  };
}

/**
 * Records a bounded positive or negative preference signal when personalization is enabled.
 * Signals require >= 2 interactions before effective weight activates (avoids single-click bias).
 */
export async function recordPreferenceSignal(userId, { group = 'category', key = '', delta = 0.15 } = {}) {
  const uid = String(userId);
  const cleanKey = String(key || '').trim().toLowerCase().slice(0, 80);
  if (!cleanKey) return null;

  const prefs = await getIntelligencePrefs(uid);
  if (!prefs.enabled || !prefs.personalizationEnabled) return null;

  const fieldMap = {
    category: 'category_weights',
    album: 'album_weights',
    memory_kind: 'memory_kind_weights',
    notif: 'notif_mute_factors',
  };
  const dbField = fieldMap[group] || 'category_weights';
  const c = await col('preference_scores');
  const existing = (await c.findOne({ user_id: uid })) || { user_id: uid };
  const currentBucket = decayMap(existing[dbField] || {}, existing.updated_at);
  const entry = currentBucket[cleanKey] || { score: 0, count: 0 };
  const nextCount = entry.count + 1;
  // Require at least 2 occurrences before applying significant weight
  const step = nextCount < 2 ? delta * 0.25 : delta;
  currentBucket[cleanKey] = {
    score: clampScore(entry.score + step),
    count: nextCount,
  };

  // Cap bucket cardinality at 60 keys to stay bounded
  const sortedEntries = Object.entries(currentBucket)
    .sort((a, b) => Math.abs(b[1].score) - Math.abs(a[1].score))
    .slice(0, 60);

  await c.updateOne(
    { user_id: uid },
    {
      $set: {
        user_id: uid,
        [dbField]: Object.fromEntries(sortedEntries),
        updated_at: new Date(),
      },
    },
    { upsert: true }
  );
  return getUserPreferences(uid);
}

/**
 * Allows users to manually adjust or declare interests transparently.
 */
export async function updateUserPreferenceControls(userId, { explicitInterests, removeKey } = {}) {
  const uid = String(userId);
  const c = await col('preference_scores');
  const existing = (await c.findOne({ user_id: uid })) || { user_id: uid };
  const setFields = { user_id: uid, updated_at: new Date() };

  if (Array.isArray(explicitInterests)) {
    setFields.explicit_interests = Array.from(
      new Set(explicitInterests.map((s) => String(s || '').trim()).filter(Boolean))
    ).slice(0, 25);
  }
  if (removeKey && removeKey.group && removeKey.key) {
    const fieldMap = {
      category: 'category_weights',
      album: 'album_weights',
      memory_kind: 'memory_kind_weights',
      notif: 'notif_mute_factors',
    };
    const dbField = fieldMap[removeKey.group];
    if (dbField && existing[dbField]) {
      const copy = normalizeBucket(existing[dbField]);
      delete copy[String(removeKey.key).toLowerCase()];
      setFields[dbField] = copy;
    }
  }

  await c.updateOne({ user_id: uid }, { $set: setFields }, { upsert: true });
  return getUserPreferences(uid);
}

export async function resetUserPreferences(userId) {
  const c = await col('preference_scores');
  await c.deleteMany({ user_id: String(userId) });
  return getUserPreferences(userId);
}
