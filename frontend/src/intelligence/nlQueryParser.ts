import { FileEntry, VisualCategory } from '../types';
import { buildSearchPlan } from './intelligenceEngine';
import { VISUAL_SYNONYMS } from './typoAndSynonyms';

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

export function parseNaturalLanguageQuery(rawInput: string, now = new Date()): ParsedNlQuery {
  const plan = buildSearchPlan(rawInput, { now });
  const f = plan.filters;
  const intent: ParsedNlQuery['intent'] =
    plan.intent === 'trip_search'
      ? 'trip'
      : plan.intent === 'memory_search'
      ? 'memories'
      : plan.intent === 'backup_audit'
      ? 'backup_audit'
      : plan.intent === 'storage_audit'
      ? 'storage_audit'
      : 'general';

  const sortBy: SearchSortMode | undefined =
    f.sortBy === 'relevance' ? undefined : f.sortBy;

  return {
    raw: plan.rawQuery,
    intent,
    kind: f.kind,
    sortBy,
    fromDate: f.fromDate,
    toDate: f.toDate,
    year: f.year,
    monthDay: f.monthDay,
    isScreenshot: f.isScreenshot,
    isFavorite: f.isFavorite,
    backupState: f.backupState === 'failed_backup' ? 'unbacked_only' : f.backupState,
    isLastTrip: f.tripSelector === 'last',
    recentUploaded: f.sortBy === 'uploaded_desc' && /\brecent/.test(plan.correctedQuery),
    locationTerms: f.locationTerms,
    visualCategories: f.visualCategories,
    keywords: f.keywords,
    clarification: plan.clarification,
  };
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
