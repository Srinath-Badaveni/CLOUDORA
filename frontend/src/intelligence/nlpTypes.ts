import { FileEntry, VisualCategory } from '../types';

export type SearchSortMode = 'relevance' | 'taken_desc' | 'taken_asc' | 'uploaded_desc' | 'size_desc';

export type NlpIntent =
  | 'media_search'
  | 'trip_search'
  | 'memory_search'
  | 'backup_audit'
  | 'storage_audit'
  | 'unsupported';

export type ConfidenceLevel = 'high' | 'medium' | 'low';

export type IndexState =
  | 'not_initialized'
  | 'initializing'
  | 'indexing'
  | 'partially_indexed'
  | 'up_to_date'
  | 'stale'
  | 'paused'
  | 'interrupted'
  | 'recovering'
  | 'rebuilding'
  | 'failed'
  | 'disabled';

export type SearchOutcome =
  | 'execute_high'
  | 'execute_medium_with_assumptions'
  | 'clarify_low_confidence'
  | 'no_matching_data'
  | 'unsupported_intent'
  | 'missing_metadata'
  | 'model_unavailable_fallback'
  | 'offline_local_only'
  | 'index_stale'
  | 'permission_unavailable'
  | 'multiple_trips_ambiguous'
  | 'invalid_date_range'
  | 'contradictory_filters'
  | 'index_recovering'
  | 'empty_library';

export interface SearchFilters {
  kind?: 'photo' | 'video' | 'document' | 'other';
  excludedKinds: Array<'photo' | 'video' | 'document' | 'other'>;
  excludeScreenshots: boolean;
  isScreenshot?: boolean;
  isFavorite?: boolean;
  backupState?: 'unbacked_only' | 'backed_up' | 'failed_backup';
  providerHint?: string;
  deviceHint?: string;
  fromDate?: string;
  toDate?: string;
  year?: number;
  monthDay?: string;
  minSizeBytes?: number;
  maxSizeBytes?: number;
  minDurationMs?: number;
  orientation?: 'landscape' | 'portrait';
  extensions: string[];
  tripSelector?: 'last' | 'previous' | 'oldest' | 'this_year' | 'named' | 'pending_confirmation';
  locationTerms: string[];
  visualCategories: VisualCategory[];
  excludedVisualCategories: VisualCategory[];
  albumHint?: string;
  keywords: string[];
  sortBy: SearchSortMode;
  groupBy?: 'none' | 'timeline' | 'trip' | 'album';
  limit?: number;
}

export interface SearchPlan {
  rawQuery: string;
  normalizedQuery: string;
  correctedQuery: string;
  corrections: Array<{ from: string; to: string }>;
  intent: NlpIntent;
  filters: SearchFilters;
  confidenceScore: number; // 0..1
  confidenceLevel: ConfidenceLevel;
  outcome: SearchOutcome;
  assumptions: string[];
  explanation: string[];
  clarification?: {
    message: string;
    suggestions: string[];
  };
  usedFollowUpContext: boolean;
  usedMlRuntime: boolean;
  inferenceMs: number;
}

export interface ConversationTurn {
  id: string;
  rawQuery: string;
  filters: SearchFilters;
  intent: NlpIntent;
  selectedTripId?: string;
  at: number;
}

export interface ConversationContextState {
  turns: ConversationTurn[];
  activeTripId?: string;
  activeAlbumId?: string;
}

export interface LocalModelStatus {
  modelId: string;
  version: string;
  expectedSha256: string;
  installed: boolean;
  loaded: boolean;
  sizeBytes: number;
  backend: 'onnx_wasm' | 'semantic_bm25_fallback';
  lowMemoryDevice: boolean;
  lastError: string | null;
  lastInferenceMs: number;
}

export interface LocalIndexSnapshot {
  schemaVersion: number;
  state: IndexState;
  totalEntries: number;
  indexedEntries: number;
  lastIndexedAt: number;
  checksum: string;
  lastError: string | null;
}

export interface IntelligenceExecutionResult {
  plan: SearchPlan;
  items: FileEntry[];
  matchedTripsCount: number;
  indexStatus: LocalIndexSnapshot;
}
