import { FileEntry, VisualCategory } from '../types';

export type SearchSortMode = 'taken_desc' | 'taken_asc' | 'uploaded_desc' | 'size_desc';

export interface ParsedNlQuery {
  raw: string;
  intent: 'general' | 'trip' | 'memories' | 'backup_audit' | 'storage_audit';
  kind?: 'photo' | 'video' | 'document' | 'other';
  sortBy?: SearchSortMode;
  fromDate?: string;
  toDate?: string;
  year?: number;
  monthDay?: string;
  isScreenshot?: boolean;
  isFavorite?: boolean;
  backupState?: 'unbacked_only' | 'backed_up';
  isLastTrip?: boolean;
  recentUploaded?: boolean;
  locationTerms: string[];
  visualCategories: VisualCategory[];
  keywords: string[];
  clarification?: {
    message: string;
    suggestions: string[];
  };
}

const MONTH_MAP: Record<string, number> = {
  january: 1, jan: 1,
  february: 2, feb: 2,
  march: 3, mar: 3,
  april: 4, apr: 4,
  may: 5,
  june: 6, jun: 6,
  july: 7, jul: 7,
  august: 8, aug: 8,
  september: 9, sep: 9, sept: 9,
  october: 10, oct: 10,
  november: 11, nov: 11,
  december: 12, dec: 12,
};

const VISUAL_SYNONYMS: Record<VisualCategory, string[]> = {
  beaches: ['beach', 'beaches', 'coast', 'ocean', 'sea', 'shore'],
  mountains: ['mountain', 'mountains', 'hill', 'hills', 'peak', 'trek'],
  sunsets: ['sunset', 'sunsets', 'sunrise', 'dusk', 'golden hour'],
  buildings: ['building', 'buildings', 'architecture', 'temple', 'city', 'monument'],
  nature: ['nature', 'forest', 'tree', 'trees', 'garden', 'park', 'waterfall'],
  food: ['food', 'meal', 'dinner', 'lunch', 'breakfast', 'cafe', 'restaurant'],
  vehicles: ['car', 'cars', 'bike', 'train', 'flight', 'vehicle', 'vehicles', 'road'],
  documents: ['receipt', 'invoice', 'bill', 'certificate', 'id card', 'ticket'],
  screenshots: ['screenshot', 'screenshots', 'screen capture'],
  events: ['birthday', 'wedding', 'party', 'festival', 'celebration', 'anniversary'],
};

const STOP_WORDS = new Set([
  'show', 'me', 'find', 'my', 'get', 'list', 'search', 'all', 'the', 'a', 'an',
  'from', 'on', 'in', 'at', 'of', 'for', 'to', 'with', 'during', 'that', 'have',
  'not', 'been', 'are', 'is', 'photos', 'photo', 'pictures', 'picture', 'pics',
  'images', 'image', 'videos', 'video', 'clips', 'files', 'file', 'documents',
  'document', 'docs', 'pdfs', 'pdf', 'taken', 'uploaded', 'saved', 'memories',
  'memory', 'largest', 'biggest', 'heavy', 'recent', 'recently', 'latest', 'new',
  'last', 'previous', 'this', 'day', 'year', 'month', 'week', 'yesterday', 'today',
  'trip', 'trips', 'travel', 'vacation', 'journey', 'backed', 'up', 'unbacked',
  'pending', 'favorites', 'favorite', 'fav', 'starred', 'particular',
]);

function isoDate(d: Date): string {
  return d.toISOString().slice(0, 10);
}

function monthRange(year: number, month1Based: number): { fromDate: string; toDate: string } {
  const from = new Date(Date.UTC(year, month1Based - 1, 1));
  const to = new Date(Date.UTC(year, month1Based, 0));
  return { fromDate: isoDate(from), toDate: isoDate(to) };
}

export function parseNaturalLanguageQuery(rawInput: string, now = new Date()): ParsedNlQuery {
  const raw = String(rawInput || '').trim();
  const lower = raw.toLowerCase().replace(/[?!.,]+/g, ' ').replace(/\s+/g, ' ').trim();

  const out: ParsedNlQuery = {
    raw,
    intent: 'general',
    locationTerms: [],
    visualCategories: [],
    keywords: [],
  };

  if (!lower) return out;

  // 1. Media kind detection
  if (/\b(photos?|pictures?|pics?|images?|selfies?|snapshots?)\b/.test(lower)) {
    out.kind = 'photo';
  } else if (/\b(videos?|clips?|movies?|recordings?)\b/.test(lower)) {
    out.kind = 'video';
  } else if (/\b(documents?|docs?|pdfs?|notes?|receipts?|invoices?)\b/.test(lower)) {
    out.kind = 'document';
  }

  // 2. Attributes & Backup status
  if (/\bscreenshots?\b/.test(lower)) {
    out.isScreenshot = true;
    out.kind = out.kind || 'photo';
  }
  if (/\b(favorites?|favourite|starred)\b/.test(lower)) {
    out.isFavorite = true;
  }
  if (/\b(not backed up|unbacked|not been backed up|without backup|pending backup)\b/.test(lower)) {
    out.backupState = 'unbacked_only';
    out.intent = 'backup_audit';
  } else if (/\b(already backed up|backed up)\b/.test(lower)) {
    out.backupState = 'backed_up';
  }

  // 3. Size / recency sorting
  if (/\b(largest|biggest|heaviest|huge|size)\b/.test(lower)) {
    out.sortBy = 'size_desc';
    out.intent = out.intent === 'general' ? 'storage_audit' : out.intent;
  } else if (/\b(recently uploaded|uploaded recently|just uploaded|latest uploads?)\b/.test(lower)) {
    out.sortBy = 'uploaded_desc';
    out.recentUploaded = true;
    const from = new Date(now.getTime() - 14 * 86400_000);
    out.fromDate = isoDate(from);
    out.toDate = isoDate(now);
  } else if (/\b(oldest|earliest|first)\b/.test(lower)) {
    out.sortBy = 'taken_asc';
  }

  // 4. Relative & absolute date expressions
  const curY = now.getUTCFullYear();
  const curM = now.getUTCMonth() + 1;
  const curD = now.getUTCDate();
  const mmDd = `${String(curM).padStart(2, '0')}-${String(curD).padStart(2, '0')}`;

  if (/\b(on this day|this day)\b/.test(lower)) {
    out.monthDay = mmDd;
    out.intent = 'memories';
    if (/\blast year\b/.test(lower)) {
      out.year = curY - 1;
      const d = isoDate(new Date(Date.UTC(curY - 1, curM - 1, curD)));
      out.fromDate = d;
      out.toDate = d;
    }
  } else if (/\btoday\b/.test(lower)) {
    const d = isoDate(now);
    out.fromDate = d;
    out.toDate = d;
  } else if (/\byesterday\b/.test(lower)) {
    const d = isoDate(new Date(now.getTime() - 86400_000));
    out.fromDate = d;
    out.toDate = d;
  } else if (/\b(last month|previous month)\b/.test(lower)) {
    const m = curM === 1 ? 12 : curM - 1;
    const y = curM === 1 ? curY - 1 : curY;
    const rng = monthRange(y, m);
    out.fromDate = rng.fromDate;
    out.toDate = rng.toDate;
  } else if (/\bthis month\b/.test(lower)) {
    const rng = monthRange(curY, curM);
    out.fromDate = rng.fromDate;
    out.toDate = rng.toDate;
  } else if (/\b(previous week|last week|past week)\b/.test(lower)) {
    out.fromDate = isoDate(new Date(now.getTime() - 7 * 86400_000));
    out.toDate = isoDate(now);
    if (lower.includes('uploaded')) out.sortBy = out.sortBy || 'uploaded_desc';
  } else if (/\blast year\b/.test(lower)) {
    out.year = curY - 1;
    out.fromDate = `${curY - 1}-01-01`;
    out.toDate = `${curY - 1}-12-31`;
  } else if (/\bthis year\b/.test(lower)) {
    out.year = curY;
    out.fromDate = `${curY}-01-01`;
    out.toDate = isoDate(now);
  }

  // Explicit YYYY-MM
  const ymMatch = lower.match(/\b(20\d{2}|19\d{2})-(0[1-9]|1[0-2])\b/);
  if (ymMatch) {
    const y = Number(ymMatch[1]);
    const m = Number(ymMatch[2]);
    const rng = monthRange(y, m);
    out.year = y;
    out.fromDate = rng.fromDate;
    out.toDate = rng.toDate;
  } else {
    // Explicit year 19xx/20xx
    const yearMatch = lower.match(/\b(20\d{2}|19\d{2})\b/);
    if (yearMatch && !out.year) {
      out.year = Number(yearMatch[1]);
      out.fromDate = out.fromDate || `${out.year}-01-01`;
      out.toDate = out.toDate || `${out.year}-12-31`;
    }
    // Named month e.g. "august" or "aug 2025"
    for (const [mName, mNum] of Object.entries(MONTH_MAP)) {
      if (new RegExp(`\\b${mName}\\b`).test(lower)) {
        const y = out.year || curY;
        const rng = monthRange(y, mNum);
        out.year = y;
        out.fromDate = rng.fromDate;
        out.toDate = rng.toDate;
        break;
      }
    }
  }

  // 5. Trip intent
  if (/\b(trips?|travel|vacation|holiday|journey)\b/.test(lower)) {
    out.intent = 'trip';
    if (/\b(last|latest|recent|previous)\b/.test(lower)) {
      out.isLastTrip = true;
    }
  } else if (/\bmemories?\b/.test(lower) && out.intent === 'general') {
    out.intent = 'memories';
  }

  // 6. Visual categories
  for (const [cat, syns] of Object.entries(VISUAL_SYNONYMS) as [VisualCategory, string[]][]) {
    if (syns.some((s) => new RegExp(`\\b${s.replace(/\s+/g, '\\s+')}\\b`).test(lower))) {
      out.visualCategories.push(cat);
    }
  }

  // 7. Location / Trip name hint ("my Tirupati photos", "from Goa", "in Ooty")
  const prepMatch = lower.match(/\b(?:in|from|at|to)\s+([a-z][a-z0-9-]{2,24})\b/);
  if (prepMatch && !STOP_WORDS.has(prepMatch[1]) && !MONTH_MAP[prepMatch[1]] && !/^\d+$/.test(prepMatch[1])) {
    out.locationTerms.push(prepMatch[1]);
  }
  const myPlaceMatch = lower.match(/\bmy\s+([a-z][a-z0-9-]{2,24})\s+(?:photos?|pictures?|pics?|videos?|trip|memories)\b/);
  if (myPlaceMatch && !STOP_WORDS.has(myPlaceMatch[1]) && !out.locationTerms.includes(myPlaceMatch[1])) {
    out.locationTerms.push(myPlaceMatch[1]);
  }

  // 8. Remaining meaningful keywords
  const tokens = lower.split(' ').filter(Boolean);
  for (const tok of tokens) {
    if (STOP_WORDS.has(tok)) continue;
    if (/^(20\d{2}|19\d{2})(-\d{2})?$/.test(tok)) continue;
    if (MONTH_MAP[tok]) continue;
    if (!out.keywords.includes(tok)) out.keywords.push(tok);
  }

  // 9. Short clarification when query is genuinely underspecified
  if (
    out.intent === 'general' &&
    !out.fromDate &&
    !out.year &&
    !out.backupState &&
    !out.sortBy &&
    !out.isScreenshot &&
    !out.isFavorite &&
    out.visualCategories.length === 0 &&
    out.locationTerms.length === 0 &&
    out.keywords.length === 0
  ) {
    out.clarification = {
      message: `Clarify what ${out.kind || 'media'} you want to filter by:`,
      suggestions: [
        'Show me photos from my last trip',
        'Show photos that have not been backed up',
        'Show my largest videos',
        'Find recently uploaded files',
      ],
    };
  } else if (
    out.intent === 'trip' &&
    !out.isLastTrip &&
    !out.fromDate &&
    !out.year &&
    out.locationTerms.length === 0 &&
    /\bparticular\b/.test(lower)
  ) {
    out.clarification = {
      message: 'Pick one of your detected trips below or add a destination/month name.',
      suggestions: ['Show me photos from my last trip'],
    };
  }

  return out;
}

export function itemMatchesVisualCategory(entry: FileEntry, categories: VisualCategory[], localTags?: string[]): boolean {
  if (categories.length === 0) return true;
  const tagSet = new Set([...(localTags || []), ...(entry.aiTags || [])].map((t) => t.toLowerCase()));
  const text = `${entry.name || ''} ${entry.locationLabel || ''} ${entry.relativePath || ''}`.toLowerCase();

  return categories.some((cat) => {
    if (tagSet.has(cat)) return true;
    if (cat === 'screenshots' && entry.isScreenshot) return true;
    if (cat === 'documents' && (entry.mediaKind === 'document' || /pdf|doc|receipt|invoice/.test(text))) return true;
    return VISUAL_SYNONYMS[cat].some((syn) => text.includes(syn));
  });
}
