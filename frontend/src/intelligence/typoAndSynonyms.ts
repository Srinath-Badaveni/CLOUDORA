import { VisualCategory } from '../types';

export const ABBREVIATIONS: Record<string, string> = {
  pic: 'photo',
  pics: 'photos',
  img: 'photo',
  imgs: 'photos',
  vid: 'video',
  vids: 'videos',
  mov: 'video',
  doc: 'document',
  docs: 'documents',
  ss: 'screenshot',
  scr: 'screenshot',
  fav: 'favorite',
  favs: 'favorites',
  unbacked: 'not backed up',
  yday: 'yesterday',
  prev: 'previous',
  vacay: 'vacation',
  bday: 'birthday',
};

export const VISUAL_SYNONYMS: Record<VisualCategory, string[]> = {
  beaches: ['beach', 'beaches', 'coast', 'coastal', 'ocean', 'sea', 'shore', 'seaside'],
  mountains: ['mountain', 'mountains', 'hill', 'hills', 'peak', 'peaks', 'trek', 'hiking'],
  sunsets: ['sunset', 'sunsets', 'sunrise', 'dusk', 'golden hour', 'twilight'],
  buildings: ['building', 'buildings', 'architecture', 'temple', 'city', 'monument', 'tower'],
  nature: ['nature', 'forest', 'tree', 'trees', 'garden', 'park', 'waterfall', 'greenery'],
  food: ['food', 'meal', 'dinner', 'lunch', 'breakfast', 'cafe', 'restaurant', 'dish'],
  vehicles: ['car', 'cars', 'bike', 'train', 'flight', 'vehicle', 'vehicles', 'road'],
  documents: ['receipt', 'invoice', 'bill', 'certificate', 'ticket', 'document', 'documents', 'pdf'],
  screenshots: ['screenshot', 'screenshots', 'screen capture'],
  events: ['birthday', 'wedding', 'party', 'festival', 'celebration', 'anniversary', 'concert'],
};

const KNOWN_VOCAB = Array.from(
  new Set([
    'photos', 'photo', 'pictures', 'picture', 'videos', 'video', 'documents', 'document',
    'screenshots', 'screenshot', 'favorites', 'favorite', 'trip', 'trips', 'vacation',
    'journey', 'travel', 'memories', 'memory', 'yesterday', 'today', 'weekend', 'month',
    'week', 'year', 'last', 'previous', 'oldest', 'latest', 'recent', 'recently',
    'largest', 'biggest', 'larger', 'smaller', 'greater', 'over', 'more', 'than',
    'backed', 'uploaded', 'excluding', 'exclude', 'except', 'without',
    'landscape', 'portrait', 'night', 'summer', 'winter', 'failed', 'pending',
    'gdrive', 'drive', 'tigris', 'dbbyte', 'filebase', 'backblaze',
    'january', 'february', 'march', 'april', 'may', 'june', 'july', 'august',
    'september', 'october', 'november', 'december',
    ...Object.values(VISUAL_SYNONYMS).flat(),
  ])
);

export function boundedLevenshtein(a: string, b: string, maxDist = 2): number {
  if (a === b) return 0;
  if (Math.abs(a.length - b.length) > maxDist) return maxDist + 1;
  const prev = new Array<number>(b.length + 1);
  const curr = new Array<number>(b.length + 1);
  for (let j = 0; j <= b.length; j++) prev[j] = j;

  for (let i = 1; i <= a.length; i++) {
    curr[0] = i;
    let rowMin = curr[0];
    for (let j = 1; j <= b.length; j++) {
      const cost = a[i - 1] === b[j - 1] ? 0 : 1;
      curr[j] = Math.min(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost);
      if (curr[j] < rowMin) rowMin = curr[j];
    }
    if (rowMin > maxDist) return maxDist + 1;
    for (let j = 0; j <= b.length; j++) prev[j] = curr[j];
  }
  return prev[b.length];
}

export function normalizeAndCorrectQuery(raw: string): {
  normalized: string;
  corrected: string;
  corrections: Array<{ from: string; to: string }>;
} {
  const normalized = String(raw || '')
    .trim()
    .toLowerCase()
    .replace(/[?!.,;]+/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();

  if (!normalized) return { normalized: '', corrected: '', corrections: [] };

  const corrections: Array<{ from: string; to: string }> = [];
  const tokens = normalized.split(' ').map((tok) => {
    if (ABBREVIATIONS[tok]) {
      corrections.push({ from: tok, to: ABBREVIATIONS[tok] });
      return ABBREVIATIONS[tok];
    }
    if (tok.length < 4 || /^\d/.test(tok) || KNOWN_VOCAB.includes(tok)) {
      return tok;
    }
    let bestWord = '';
    let bestDist = 3;
    const maxAllowed = tok.length >= 6 ? 2 : 1;
    for (const cand of KNOWN_VOCAB) {
      if (cand[0] !== tok[0]) continue;
      const d = boundedLevenshtein(tok, cand, maxAllowed);
      if (d <= maxAllowed && d < bestDist) {
        bestDist = d;
        bestWord = cand;
      }
    }
    if (bestWord) {
      corrections.push({ from: tok, to: bestWord });
      return bestWord;
    }
    return tok;
  });

  return {
    normalized,
    corrected: tokens.join(' ').replace(/\s+/g, ' ').trim(),
    corrections,
  };
}
