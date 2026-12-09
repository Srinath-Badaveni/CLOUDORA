import { DetectedTripDto, FileEntry, PreferenceProfileDto, VisualCategory } from '../types';
import {
  explainActiveFilters,
  isFollowUpQuery,
  mergeWithPreviousFilters,
} from './conversationalContext';
import { sharedLocalModelRuntime } from './localModelRuntime';
import {
  ConfidenceLevel,
  ConversationContextState,
  NlpIntent,
  SearchFilters,
  SearchOutcome,
  SearchPlan,
  SearchSortMode,
} from './nlpTypes';
import { normalizeAndCorrectQuery, VISUAL_SYNONYMS } from './typoAndSynonyms';

const MONTH_MAP: Record<string, number> = {
  january: 1, jan: 1, february: 2, feb: 2, march: 3, mar: 3, april: 4, apr: 4,
  may: 5, june: 6, jun: 6, july: 7, jul: 7, august: 8, aug: 8,
  september: 9, sep: 9, sept: 9, october: 10, oct: 10, november: 11, nov: 11, december: 12, dec: 12,
};

const STOP_WORDS = new Set([
  'show', 'me', 'find', 'my', 'get', 'list', 'search', 'open', 'where', 'all', 'the', 'a', 'an',
  'from', 'on', 'in', 'at', 'of', 'for', 'to', 'with', 'during', 'that', 'have', 'not', 'been',
  'are', 'is', 'i', 'took', 'photos', 'photo', 'pictures', 'picture', 'pics', 'images', 'image',
  'videos', 'video', 'clips', 'files', 'file', 'documents', 'document', 'pdfs', 'pdf', 'taken',
  'uploaded', 'saved', 'memories', 'memory', 'largest', 'biggest', 'heaviest', 'large', 'big',
  'recent', 'recently', 'latest', 'new', 'last', 'previous', 'oldest', 'this', 'day', 'year',
  'month', 'week', 'weekend', 'yesterday', 'today', 'trip', 'trips', 'travel', 'vacation',
  'journey', 'backed', 'up', 'unbacked', 'pending', 'favorites', 'favorite', 'starred',
  'particular', 'only', 'just', 'now', 'sort', 'by', 'first', 'excluding', 'exclude', 'except',
  'without', 'larger', 'than', 'smaller', 'mb', 'gb', 'before', 'after', 'between', 'and',
  'stored', 'waiting', 'failed', 'error', 'errors', 'incomplete', 'summer', 'winter', 'morning',
  'night', 'landscape', 'portrait', 'one', 'before',
]);

const UNSUPPORTED_PATTERNS = [
  /\b(weather|forecast|news|stock|bitcoin|recipe|translate|joke|poem|write code)\b/,
  /\bwho is in\b|\bfaces?\b|\brecognize person\b/,
];

function isoDate(d: Date): string {
  return d.toISOString().slice(0, 10);
}

function monthRange(y: number, m1: number): { fromDate: string; toDate: string } {
  return {
    fromDate: isoDate(new Date(Date.UTC(y, m1 - 1, 1))),
    toDate: isoDate(new Date(Date.UTC(y, m1, 0))),
  };
}

function emptyFilters(): SearchFilters {
  return {
    excludedKinds: [],
    excludeScreenshots: false,
    extensions: [],
    locationTerms: [],
    visualCategories: [],
    excludedVisualCategories: [],
    keywords: [],
    sortBy: 'relevance',
    groupBy: 'none',
  };
}

export function buildSearchPlan(
  rawQuery: string,
  options: {
    now?: Date;
    context?: ConversationContextState;
    onDeviceNlpEnabled?: boolean;
    isOffline?: boolean;
    isIndexStale?: boolean;
    hasNoMedia?: boolean;
    hasLocationPermission?: boolean;
    visualAnalysisEnabled?: boolean;
    candidateTrips?: DetectedTripDto[];
  } = {}
): SearchPlan {
  const now = options.now || new Date();
  const { normalized, corrected, corrections } = normalizeAndCorrectQuery(rawQuery);
  const filters = emptyFilters();
  const assumptions: string[] = [];
  const explanation: string[] = [];

  if (!normalized) {
    return {
      rawQuery,
      normalizedQuery: '',
      correctedQuery: '',
      corrections: [],
      intent: 'media_search',
      filters,
      confidenceScore: 1,
      confidenceLevel: 'high',
      outcome: options.hasNoMedia ? 'empty_library' : 'execute_high',
      assumptions,
      explanation,
      usedFollowUpContext: false,
      usedMlRuntime: false,
      inferenceMs: 0,
    };
  }

  // Unsupported intent check (external world Q&A or face recognition)
  if (UNSUPPORTED_PATTERNS.some((rx) => rx.test(corrected))) {
    return {
      rawQuery,
      normalizedQuery: normalized,
      correctedQuery: corrected,
      corrections,
      intent: 'unsupported',
      filters,
      confidenceScore: 0.9,
      confidenceLevel: 'high',
      outcome: 'unsupported_intent',
      assumptions,
      explanation: ['Cloudora Search is strictly private, offline, and does not run face recognition or external web lookups.'],
      clarification: {
        message: 'This query is outside Cloudora’s private on-device scope. Try searching by trip, date, backup status, size, or local scene tag:',
        suggestions: ['Show photos from my last trip', 'Show videos not backed up', 'Show largest videos from 2025'],
      },
      usedFollowUpContext: false,
      usedMlRuntime: false,
      inferenceMs: 0,
    };
  }

  // Stages 3-5: Layer A Deterministic Extraction + Negation + Size + Temporal
  let intent: NlpIntent = 'media_search';

  // Exclusions ("excluding screenshots", "except videos", "without documents")
  const exclMatch = corrected.match(/\b(?:excluding|exclude|except|without)\s+([a-z\s]+?)(?:\s+(?:from|in|on|sort|that)|$)/);
  if (exclMatch) {
    const phrase = exclMatch[1];
    if (/\bscreenshots?\b/.test(phrase)) filters.excludeScreenshots = true;
    if (/\bvideos?\b/.test(phrase)) filters.excludedKinds.push('video');
    if (/\b(photos?|pictures?|images?)\b/.test(phrase)) filters.excludedKinds.push('photo');
    if (/\b(documents?|pdfs?)\b/.test(phrase)) filters.excludedKinds.push('document');
    for (const [cat, syns] of Object.entries(VISUAL_SYNONYMS) as [VisualCategory, string[]][]) {
      if (syns.some((s) => phrase.includes(s))) filters.excludedVisualCategories.push(cat);
    }
  }
  const positiveText = exclMatch ? corrected.replace(exclMatch[0], ' ') : corrected;

  // Positive media kind
  if (/\b(photos?|pictures?|images?|selfies?|snapshots?|photographs?)\b/.test(positiveText)) {
    filters.kind = 'photo';
  } else if (/\b(videos?|clips?|movies?|recordings?)\b/.test(positiveText)) {
    filters.kind = 'video';
  } else if (/\b(documents?|pdfs?|notes?|receipts?|invoices?|bills?)\b/.test(positiveText)) {
    filters.kind = 'document';
  }

  if (/\bscreenshots?\b/.test(positiveText)) {
    filters.isScreenshot = true;
    filters.kind = filters.kind || 'photo';
  }
  if (/\b(favorites?|favourite|starred)\b/.test(corrected)) {
    filters.isFavorite = true;
  }
  if (/\blandscape\b/.test(corrected)) filters.orientation = 'landscape';
  if (/\bportrait\b/.test(corrected)) filters.orientation = 'portrait';

  // Numeric size thresholds ("larger than 100 MB", "> 50mb", "large videos")
  const sizeGt = corrected.match(/\b(?:larger|bigger|greater|over|more)\s+than\s+(\d+(?:\.\d+)?)\s*(mb|gb|kb)?\b/);
  if (sizeGt) {
    const val = Number(sizeGt[1]);
    const unit = sizeGt[2] || 'mb';
    const mult = unit === 'gb' ? 1024 ** 3 : unit === 'kb' ? 1024 : 1024 ** 2;
    filters.minSizeBytes = Math.round(val * mult);
  } else if (/\b(largest|biggest|heaviest)\b/.test(corrected)) {
    filters.sortBy = 'size_desc';
    intent = 'storage_audit';
  } else if (/\blarge\b/.test(corrected)) {
    const defaultMb = filters.kind === 'video' ? 50 : 5;
    filters.minSizeBytes = defaultMb * 1024 * 1024;
    assumptions.push(`Interpreted "large" as >= ${defaultMb} MB`);
  }

  // Backup & provider filters
  if (/\b(not backed up|unbacked|not been backed up|without backup|waiting for backup|pending backup|incomplete backup)\b/.test(corrected)) {
    filters.backupState = 'unbacked_only';
    intent = 'backup_audit';
  } else if (/\b(failed uploads?|backup errors?|failed backup|failed)\b/.test(corrected)) {
    filters.backupState = 'failed_backup';
    intent = 'backup_audit';
  } else if (/\balready backed up|backed up\b/.test(corrected)) {
    filters.backupState = 'backed_up';
  }

  const provMatch = corrected.match(/\b(google drive|gdrive|tigris|dbbyte|filebase|backblaze|b2)\b/);
  if (provMatch) {
    filters.providerHint = provMatch[1].includes('drive') ? 'gdrive' : provMatch[1] === 'b2' ? 'backblaze' : provMatch[1];
  }

  // Sorting & grouping
  if (/\b(oldest|earliest)\b/.test(corrected)) {
    filters.sortBy = 'taken_asc';
  } else if (/\b(recently uploaded|uploaded recently|just uploaded|latest uploads?)\b/.test(corrected)) {
    filters.sortBy = 'uploaded_desc';
    filters.fromDate = isoDate(new Date(now.getTime() - 14 * 86400_000));
    filters.toDate = isoDate(now);
    assumptions.push('Interpreted "recently uploaded" as last 14 days');
  }

  // Temporal resolution
  const curY = now.getUTCFullYear();
  const curM = now.getUTCMonth() + 1;
  const curD = now.getUTCDate();
  const mmDd = `${String(curM).padStart(2, '0')}-${String(curD).padStart(2, '0')}`;

  const betweenMatch = corrected.match(/\bbetween\s+(20\d{2}-\d{2}-\d{2})\s+and\s+(20\d{2}-\d{2}-\d{2})\b/);
  if (betweenMatch) {
    filters.fromDate = betweenMatch[1];
    filters.toDate = betweenMatch[2];
  } else if (/\bon this day|same day last year\b/.test(corrected)) {
    filters.monthDay = mmDd;
    intent = 'memory_search';
    if (/\blast year\b/.test(corrected)) {
      filters.year = curY - 1;
      const d = isoDate(new Date(Date.UTC(curY - 1, curM - 1, curD)));
      filters.fromDate = d;
      filters.toDate = d;
    }
  } else if (/\btoday\b/.test(corrected)) {
    const d = isoDate(now);
    filters.fromDate = d;
    filters.toDate = d;
  } else if (/\byesterday\b/.test(corrected)) {
    const d = isoDate(new Date(now.getTime() - 86400_000));
    filters.fromDate = d;
    filters.toDate = d;
  } else if (/\blast weekend\b/.test(corrected)) {
    const dayOfWeek = now.getUTCDay();
    const daysSinceSunday = dayOfWeek === 0 ? 7 : dayOfWeek;
    const lastSun = new Date(now.getTime() - daysSinceSunday * 86400_000);
    const lastSat = new Date(lastSun.getTime() - 86400_000);
    filters.fromDate = isoDate(lastSat);
    filters.toDate = isoDate(lastSun);
  } else if (/\b(last month|previous month)\b/.test(corrected)) {
    const m = curM === 1 ? 12 : curM - 1;
    const y = curM === 1 ? curY - 1 : curY;
    Object.assign(filters, monthRange(y, m));
  } else if (/\bthis month\b/.test(corrected)) {
    Object.assign(filters, monthRange(curY, curM));
  } else if (/\b(last week|previous week|past week)\b/.test(corrected)) {
    filters.fromDate = isoDate(new Date(now.getTime() - 7 * 86400_000));
    filters.toDate = isoDate(now);
  } else if (/\bthis week\b/.test(corrected)) {
    const diff = now.getUTCDay();
    filters.fromDate = isoDate(new Date(now.getTime() - diff * 86400_000));
    filters.toDate = isoDate(now);
  } else if (/\b(last year|previous year)\b/.test(corrected)) {
    filters.year = curY - 1;
    filters.fromDate = `${curY - 1}-01-01`;
    filters.toDate = `${curY - 1}-12-31`;
  } else if (/\bthis year\b/.test(corrected)) {
    filters.year = curY;
    filters.fromDate = `${curY}-01-01`;
    filters.toDate = isoDate(now);
  } else if (/\blast summer\b/.test(corrected)) {
    filters.year = curY - 1;
    filters.fromDate = `${curY - 1}-06-01`;
    filters.toDate = `${curY - 1}-08-31`;
    assumptions.push('Interpreted "last summer" as Jun–Aug of previous year');
  }

  // Explicit YYYY-MM or YYYY or Month (skip if explicit "between A and B" was already parsed)
  if (!betweenMatch) {
    const ymMatch = corrected.match(/\b(20\d{2}|19\d{2})-(0[1-9]|1[0-2])\b/);
    if (ymMatch) {
      const y = Number(ymMatch[1]);
      const m = Number(ymMatch[2]);
      filters.year = y;
      Object.assign(filters, monthRange(y, m));
    } else {
      const yMatch = corrected.match(/\b(20\d{2}|19\d{2})\b/);
      if (yMatch && !filters.year) {
        filters.year = Number(yMatch[1]);
        filters.fromDate = filters.fromDate || `${filters.year}-01-01`;
        filters.toDate = filters.toDate || `${filters.year}-12-31`;
      }
      for (const [mName, mNum] of Object.entries(MONTH_MAP)) {
        if (new RegExp(`\\b${mName}\\b`).test(corrected)) {
          const y = filters.year || curY;
          filters.year = y;
          Object.assign(filters, monthRange(y, mNum));
          break;
        }
      }
    }
  }

  // Before / After date
  const beforeMatch = corrected.match(/\bbefore\s+(20\d{2}-\d{2}-\d{2}|20\d{2})\b/);
  if (beforeMatch) {
    filters.toDate = beforeMatch[1].length === 4 ? `${beforeMatch[1]}-01-01` : beforeMatch[1];
  }
  const afterMatch = corrected.match(/\bafter\s+(20\d{2}-\d{2}-\d{2}|20\d{2})\b/);
  if (afterMatch) {
    filters.fromDate = afterMatch[1].length === 4 ? `${afterMatch[1]}-12-31` : afterMatch[1];
  }

  // Trip detection intent ("last trip", "trip before the latest one", "previous vacation", "oldest trip")
  if (/\b(trips?|vacation|holiday|journey|travel)\b/.test(corrected)) {
    intent = 'trip_search';
    filters.groupBy = 'trip';
    if (/\b(trip before the latest|previous trip|previous vacation|before the latest)\b/.test(corrected)) {
      filters.tripSelector = 'previous';
    } else if (/\boldest trip\b/.test(corrected)) {
      filters.tripSelector = 'oldest';
    } else if (/\bawaiting confirmation|possible trips?\b/.test(corrected)) {
      filters.tripSelector = 'pending_confirmation';
    } else if (/\bthis year\b/.test(corrected)) {
      filters.tripSelector = 'this_year';
    } else if (/\b(last|latest|recent)\b/.test(corrected)) {
      filters.tripSelector = 'last';
    } else {
      filters.tripSelector = 'named';
    }
  } else if (/\bmemories?\b/.test(corrected) && intent === 'media_search') {
    intent = 'memory_search';
  }

  // Visual categories (only enabled when visual analysis is allowed)
  if (options.visualAnalysisEnabled !== false) {
    for (const [cat, syns] of Object.entries(VISUAL_SYNONYMS) as [VisualCategory, string[]][]) {
      if (filters.excludedVisualCategories.includes(cat)) continue;
      if (syns.some((s) => new RegExp(`\\b${s.replace(/\s+/g, '\\s+')}\\b`).test(corrected))) {
        filters.visualCategories.push(cat);
      }
    }
  }

  // Location extraction
  const prepLoc = corrected.match(/\b(?:in|from|at|to|near)\s+([a-z][a-z0-9-]{2,24})\b/);
  if (prepLoc && !STOP_WORDS.has(prepLoc[1]) && !MONTH_MAP[prepLoc[1]] && !/^\d+$/.test(prepLoc[1])) {
    filters.locationTerms.push(prepLoc[1]);
  }
  const myLoc = corrected.match(/\bmy\s+([a-z][a-z0-9-]{2,24})\s+(?:photos?|pictures?|videos?|trip|memories)\b/);
  if (myLoc && !STOP_WORDS.has(myLoc[1]) && !filters.locationTerms.includes(myLoc[1])) {
    filters.locationTerms.push(myLoc[1]);
  }

  // Remaining keywords (scan positiveText so excluded terms don't become required keywords)
  for (const tok of positiveText.split(' ')) {
    if (!tok || STOP_WORDS.has(tok) || MONTH_MAP[tok] || /^(?:19|20)\d{2}(?:-\d{2}){0,2}$/.test(tok) || /^\d+(?:\.\d+)?$/.test(tok)) continue;
    if (!filters.keywords.includes(tok)) filters.keywords.push(tok);
  }

  // Stage 6: Context Resolution (Multi-turn follow-up queries)
  const prevTurn = options.context?.turns[options.context.turns.length - 1];
  let usedFollowUpContext = false;
  let mergedFilters = filters;
  if (prevTurn && isFollowUpQuery(corrected, true)) {
    mergedFilters = mergeWithPreviousFilters(prevTurn.filters, filters, corrected);
    if (intent === 'media_search' && prevTurn.intent !== 'media_search') intent = prevTurn.intent;
    usedFollowUpContext = true;
    explanation.push(`Refined previous search: "${prevTurn.rawQuery}"`);
  }

  // Stage 3/Layer B: On-device ML semantic fallback classification if deterministic intent remained generic
  let usedMlRuntime = false;
  let inferenceMs = 0;
  let mlScore = 0;
  if (options.onDeviceNlpEnabled !== false) {
    const ml = sharedLocalModelRuntime.classifyIntentOffline(corrected);
    usedMlRuntime = true;
    inferenceMs = ml.inferenceMs;
    mlScore = ml.score;
    if (intent === 'media_search' && mergedFilters.keywords.length === 0 && !mergedFilters.kind && ml.score >= 0.28) {
      intent = ml.intent;
      assumptions.push(`Matched local semantic intent (${intent})`);
    }
  }

  // Stage 7: Deterministic Validation (Contradictions & Invalid Dates)
  if (mergedFilters.fromDate && mergedFilters.toDate && mergedFilters.fromDate > mergedFilters.toDate) {
    return {
      rawQuery,
      normalizedQuery: normalized,
      correctedQuery: corrected,
      corrections,
      intent,
      filters: mergedFilters,
      confidenceScore: 0.25,
      confidenceLevel: 'low',
      outcome: 'invalid_date_range',
      assumptions,
      explanation: [`Start date (${mergedFilters.fromDate}) is after end date (${mergedFilters.toDate}).`],
      clarification: {
        message: `Invalid date range: ${mergedFilters.fromDate} is after ${mergedFilters.toDate}. Please flip or adjust the dates.`,
        suggestions: ['Show photos from last month', 'Show photos from 2025'],
      },
      usedFollowUpContext,
      usedMlRuntime,
      inferenceMs,
    };
  }

  if (
    (mergedFilters.kind && mergedFilters.excludedKinds.includes(mergedFilters.kind)) ||
    (mergedFilters.isScreenshot && mergedFilters.excludeScreenshots)
  ) {
    return {
      rawQuery,
      normalizedQuery: normalized,
      correctedQuery: corrected,
      corrections,
      intent,
      filters: mergedFilters,
      confidenceScore: 0.2,
      confidenceLevel: 'low',
      outcome: 'contradictory_filters',
      assumptions,
      explanation: ['Query both requires and excludes the same media filter.'],
      clarification: {
        message: 'Your query contains contradictory filters (including and excluding the same media type).',
        suggestions: ['Show photos excluding screenshots', 'Show videos from last month'],
      },
      usedFollowUpContext,
      usedMlRuntime,
      inferenceMs,
    };
  }

  // Stage 11: Confidence Scoring & Outcome Resolution
  const signalCount =
    (mergedFilters.kind ? 1 : 0) +
    (mergedFilters.fromDate || mergedFilters.year || mergedFilters.monthDay ? 1 : 0) +
    (mergedFilters.backupState ? 1 : 0) +
    (mergedFilters.tripSelector ? 1 : 0) +
    (mergedFilters.minSizeBytes || mergedFilters.sortBy !== 'relevance' ? 1 : 0) +
    (mergedFilters.visualCategories.length > 0 ? 1 : 0) +
    (mergedFilters.locationTerms.length > 0 ? 1 : 0) +
    (mergedFilters.keywords.length > 0 ? 0.5 : 0);

  let confidenceScore = Math.min(0.98, 0.38 + signalCount * 0.18 + (mlScore >= 0.25 ? 0.08 : 0) - corrections.length * 0.04);
  confidenceScore = Math.max(0.15, Number(confidenceScore.toFixed(2)));
  const confidenceLevel: ConfidenceLevel =
    confidenceScore >= 0.72 ? 'high' : confidenceScore >= 0.48 ? 'medium' : 'low';

  let outcome: SearchOutcome =
    confidenceLevel === 'high'
      ? 'execute_high'
      : confidenceLevel === 'medium'
      ? 'execute_medium_with_assumptions'
      : 'clarify_low_confidence';

  if (options.hasNoMedia) outcome = 'empty_library';
  else if (options.isOffline) outcome = 'offline_local_only';
  else if (options.isIndexStale) outcome = 'index_stale';
  else if (
    mergedFilters.tripSelector === 'named' &&
    mergedFilters.locationTerms.length === 0 &&
    (options.candidateTrips?.length || 0) > 1
  ) {
    outcome = 'multiple_trips_ambiguous';
  }

  let clarification: SearchPlan['clarification'];
  if (outcome === 'clarify_low_confidence') {
    clarification = {
      message: `Did you want to narrow down "${rawQuery}"?`,
      suggestions: [
        'Show photos from my last trip',
        'Show photos not backed up',
        'Show largest videos',
        'Find recently uploaded files',
      ],
    };
  } else if (outcome === 'multiple_trips_ambiguous') {
    clarification = {
      message: 'Multiple trips detected — pick one below or specify a place/date:',
      suggestions: ['Show photos from my last trip', 'Show photos from the previous trip'],
    };
  }

  explanation.push(...explainActiveFilters(mergedFilters));

  return {
    rawQuery,
    normalizedQuery: normalized,
    correctedQuery: corrected,
    corrections,
    intent,
    filters: mergedFilters,
    confidenceScore,
    confidenceLevel,
    outcome,
    assumptions,
    explanation,
    clarification,
    usedFollowUpContext,
    usedMlRuntime,
    inferenceMs,
  };
}

export function executePlanLocally(
  entries: FileEntry[],
  plan: SearchPlan,
  trips: DetectedTripDto[],
  visualTagMap: Record<string, VisualCategory[]>,
  preferences?: PreferenceProfileDto | null
): { items: FileEntry[]; matchedTrips: DetectedTripDto[] } {
  const f = plan.filters;
  const visibleTrips = trips.filter((t) => t.status !== 'dismissed');

  let matchedTrips: DetectedTripDto[] = [];
  if (f.tripSelector) {
    if (f.tripSelector === 'last') matchedTrips = visibleTrips.slice(0, 1);
    else if (f.tripSelector === 'previous') matchedTrips = visibleTrips.slice(1, 2);
    else if (f.tripSelector === 'oldest') matchedTrips = visibleTrips.slice(-1);
    else if (f.tripSelector === 'pending_confirmation') matchedTrips = visibleTrips.filter((t) => t.status === 'detected');
    else if (f.locationTerms.length > 0) {
      matchedTrips = visibleTrips.filter((t) =>
        f.locationTerms.some((term) => `${t.title || ''} ${t.destination || ''}`.toLowerCase().includes(term))
      );
    } else matchedTrips = visibleTrips;
  } else if (f.locationTerms.length > 0) {
    matchedTrips = visibleTrips.filter((t) =>
      f.locationTerms.some((term) => `${t.title || ''} ${t.destination || ''}`.toLowerCase().includes(term))
    );
  }

  const tripEntrySet =
    plan.intent === 'trip_search' && matchedTrips.length > 0
      ? new Set(matchedTrips.flatMap((t) => t.entryIds || []))
      : null;

  const fromMs = f.fromDate ? new Date(`${f.fromDate}T00:00:00Z`).getTime() : null;
  const toMs = f.toDate ? new Date(`${f.toDate}T23:59:59Z`).getTime() : null;

  const scored: Array<{ entry: FileEntry; score: number }> = [];

  for (const entry of entries) {
    const ext = (entry.name || '').toLowerCase().split('.').pop() || '';
    const mc = (entry.mimeCategory || '').toLowerCase();
    const kind: 'photo' | 'video' | 'document' | 'other' =
      entry.mediaKind === 'photo' || mc === 'image' || mc === 'photo'
        ? 'photo'
        : entry.mediaKind === 'video' || mc === 'video'
        ? 'video'
        : entry.mediaKind === 'document' || mc === 'document' || ext === 'pdf'
        ? 'document'
        : 'other';

    if (f.kind && kind !== f.kind) continue;
    if (f.excludedKinds.includes(kind)) continue;
    const localTags = visualTagMap[entry.entryId || entry.relativePath || ''] || [];
    const isShot = Boolean(entry.isScreenshot || localTags.includes('screenshots'));
    if (f.isScreenshot && !isShot) continue;
    if (f.excludeScreenshots && isShot) continue;
    if (f.isFavorite && !entry.isFavorite) continue;

    if (f.orientation === 'landscape' && entry.width && entry.height && entry.width <= entry.height) continue;
    if (f.orientation === 'portrait' && entry.width && entry.height && entry.height <= entry.width) continue;

    const sizeBytes = Number(entry.plainSize || entry.size || 0);
    if (f.minSizeBytes && sizeBytes < f.minSizeBytes) continue;
    if (f.maxSizeBytes && sizeBytes > f.maxSizeBytes) continue;

    const isBackedUp = Boolean(
      (entry.driveFileId && entry.storageBackend !== 'staged') || entry.inDrive || entry.inCloudCache || entry.hasVideoCache
    );
    if (f.backupState === 'unbacked_only' && isBackedUp) continue;
    if (f.backupState === 'backed_up' && !isBackedUp) continue;
    if (f.providerHint && !(entry.cloudCacheProvider || entry.videoCacheProvider || entry.storageBackend || '').toLowerCase().includes(f.providerHint)) {
      if (f.providerHint !== 'gdrive' || !entry.inDrive) continue;
    }

    if (tripEntrySet && (!entry.entryId || !tripEntrySet.has(entry.entryId))) continue;

    const takenIso = entry.takenAt || entry.modifiedAt || '';
    const tsMs = takenIso ? new Date(takenIso).getTime() : NaN;
    if (fromMs && Number.isFinite(tsMs) && tsMs < fromMs) continue;
    if (toMs && Number.isFinite(tsMs) && tsMs > toMs) continue;
    if (f.monthDay && entry.captureDay && !entry.captureDay.endsWith(`-${f.monthDay}`)) continue;

    const hay = [
      entry.name,
      entry.relativePath,
      entry.locationLabel,
      entry.cameraModel,
      localTags.join(' '),
      ...(entry.aiTags || []),
    ]
      .filter(Boolean)
      .join(' ')
      .toLowerCase();

    if (f.visualCategories.length > 0) {
      const catHit = f.visualCategories.some(
        (cat) => localTags.includes(cat) || VISUAL_SYNONYMS[cat].some((syn) => hay.includes(syn))
      );
      if (!catHit) continue;
    }
    if (f.excludedVisualCategories.some((cat) => localTags.includes(cat))) continue;

    if (f.locationTerms.length > 0) {
      const hitLoc = f.locationTerms.some((t) => hay.includes(t)) || (tripEntrySet && entry.entryId && tripEntrySet.has(entry.entryId));
      if (!hitLoc) continue;
    }

    if (f.keywords.length > 0 && !f.keywords.every((k) => hay.includes(k))) continue;

    // Stage 10: Result Ranking Service (recency + semantic similarity + bounded preference boost)
    let score = 1.0;
    if (entry.isFavorite) score += 0.2;
    if (plan.correctedQuery) score += sharedLocalModelRuntime.semanticSimilarity(plan.correctedQuery, hay) * 0.5;
    if (preferences && !preferences.disabled) {
      const prefKind = preferences.searchCategories.find((c) => c.key === kind || f.visualCategories.includes(c.key as VisualCategory));
      if (prefKind && prefKind.count >= 2) score += prefKind.score * 0.25;
    }
    scored.push({ entry, score });
  }

  const sortBy: SearchSortMode = f.sortBy || 'relevance';
  if (sortBy === 'size_desc') {
    scored.sort((a, b) => Number(b.entry.size || 0) - Number(a.entry.size || 0));
  } else if (sortBy === 'taken_asc') {
    scored.sort((a, b) => new Date(a.entry.takenAt || a.entry.modifiedAt || 0).getTime() - new Date(b.entry.takenAt || b.entry.modifiedAt || 0).getTime());
  } else if (sortBy === 'taken_desc' || sortBy === 'uploaded_desc') {
    scored.sort((a, b) => new Date(b.entry.takenAt || b.entry.modifiedAt || 0).getTime() - new Date(a.entry.takenAt || a.entry.modifiedAt || 0).getTime());
  } else {
    scored.sort((a, b) => {
      const diff = b.score - a.score;
      if (Math.abs(diff) > 0.05) return diff;
      return new Date(b.entry.takenAt || b.entry.modifiedAt || 0).getTime() - new Date(a.entry.takenAt || a.entry.modifiedAt || 0).getTime();
    });
  }

  return { items: scored.map((s) => s.entry), matchedTrips };
}
