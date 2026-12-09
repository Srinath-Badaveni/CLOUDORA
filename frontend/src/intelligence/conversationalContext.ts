import { ConversationContextState, SearchFilters, NlpIntent } from './nlpTypes';

const MAX_TURNS = 10;

export function createEmptyContext(): ConversationContextState {
  return { turns: [] };
}

export function isFollowUpQuery(correctedQuery: string, hasPriorTurn: boolean): boolean {
  if (!hasPriorTurn) return false;
  const q = correctedQuery.trim();
  if (!q) return false;

  // Explicit follow-up / modifier patterns
  if (
    /^(only|just|now|also|but|except|exclude|excluding|without|sort|show the oldest|oldest first|newest first|largest first|previous trip|next trip)\b/.test(
      q
    )
  ) {
    return true;
  }
  const wordCount = q.split(' ').length;
  if (wordCount <= 3 && /^(videos?|photos?|documents?|screenshots?|oldest|newest|largest|favorites?)$/.test(q)) {
    return true;
  }
  return false;
}

export function mergeWithPreviousFilters(prev: SearchFilters, delta: Partial<SearchFilters>, correctedQuery: string): SearchFilters {
  const next: SearchFilters = {
    ...prev,
    excludedKinds: [...prev.excludedKinds],
    extensions: [...prev.extensions],
    locationTerms: [...prev.locationTerms],
    visualCategories: [...prev.visualCategories],
    excludedVisualCategories: [...prev.excludedVisualCategories],
    keywords: [...prev.keywords],
  };

  if (delta.kind) {
    next.kind = delta.kind;
    next.excludedKinds = next.excludedKinds.filter((k) => k !== delta.kind);
  }
  if (delta.excludedKinds && delta.excludedKinds.length > 0) {
    for (const ek of delta.excludedKinds) {
      if (!next.excludedKinds.includes(ek)) next.excludedKinds.push(ek);
    }
  }
  if (delta.excludeScreenshots) {
    next.excludeScreenshots = true;
    next.isScreenshot = false;
  } else if (delta.isScreenshot !== undefined) {
    next.isScreenshot = delta.isScreenshot;
    if (delta.isScreenshot) next.excludeScreenshots = false;
  }
  if (delta.sortBy && delta.sortBy !== 'relevance') next.sortBy = delta.sortBy;
  if (delta.backupState) next.backupState = delta.backupState;
  if (delta.tripSelector) next.tripSelector = delta.tripSelector;
  if (delta.fromDate) next.fromDate = delta.fromDate;
  if (delta.toDate) next.toDate = delta.toDate;
  if (delta.year) next.year = delta.year;
  if (delta.minSizeBytes) next.minSizeBytes = delta.minSizeBytes;
  if (delta.visualCategories && delta.visualCategories.length > 0) {
    next.visualCategories = Array.from(new Set([...next.visualCategories, ...delta.visualCategories]));
  }
  if (delta.excludedVisualCategories && delta.excludedVisualCategories.length > 0) {
    next.excludedVisualCategories = Array.from(
      new Set([...next.excludedVisualCategories, ...delta.excludedVisualCategories])
    );
  }

  // Handle "previous trip" shift
  if (/\bprevious trip\b/.test(correctedQuery) && prev.tripSelector === 'last') {
    next.tripSelector = 'previous';
  }
  return next;
}

export function pushConversationTurn(
  ctx: ConversationContextState,
  rawQuery: string,
  intent: NlpIntent,
  filters: SearchFilters,
  selectedTripId?: string
): ConversationContextState {
  const nextTurns = [
    ...ctx.turns,
    {
      id: `turn_${Date.now()}_${ctx.turns.length}`,
      rawQuery,
      filters,
      intent,
      selectedTripId,
      at: Date.now(),
    },
  ].slice(-MAX_TURNS);

  return {
    ...ctx,
    turns: nextTurns,
    activeTripId: selectedTripId || ctx.activeTripId,
  };
}

export function undoLastConversationTurn(ctx: ConversationContextState): ConversationContextState {
  if (ctx.turns.length === 0) return ctx;
  const nextTurns = ctx.turns.slice(0, -1);
  return {
    ...ctx,
    turns: nextTurns,
    activeTripId: nextTurns[nextTurns.length - 1]?.selectedTripId,
  };
}

export function explainActiveFilters(filters: SearchFilters): string[] {
  const parts: string[] = [];
  if (filters.kind) parts.push(`Type: ${filters.kind}`);
  if (filters.excludedKinds.length > 0) parts.push(`Excluding: ${filters.excludedKinds.join(', ')}`);
  if (filters.excludeScreenshots) parts.push('Excluding screenshots');
  if (filters.isScreenshot) parts.push('Screenshots only');
  if (filters.isFavorite) parts.push('Favorites only');
  if (filters.backupState === 'unbacked_only') parts.push('Not backed up');
  if (filters.backupState === 'failed_backup') parts.push('Backup failed');
  if (filters.backupState === 'backed_up') parts.push('Backed up');
  if (filters.tripSelector) parts.push(`Trip: ${filters.tripSelector}`);
  if (filters.fromDate || filters.toDate) parts.push(`Dates: ${filters.fromDate || '…'} → ${filters.toDate || '…'}`);
  if (filters.minSizeBytes) parts.push(`Size ≥ ${Math.round(filters.minSizeBytes / (1024 * 1024))} MB`);
  if (filters.visualCategories.length > 0) parts.push(`Visual: ${filters.visualCategories.join(', ')}`);
  if (filters.locationTerms.length > 0) parts.push(`Place: ${filters.locationTerms.join(', ')}`);
  if (filters.providerHint) parts.push(`Provider: ${filters.providerHint}`);
  if (filters.sortBy && filters.sortBy !== 'relevance') parts.push(`Sort: ${filters.sortBy}`);
  return parts;
}
