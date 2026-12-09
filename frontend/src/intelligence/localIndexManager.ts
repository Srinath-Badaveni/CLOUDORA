import { FileEntry } from '../types';
import { getIdbRecord, putIdbRecord } from '../utils/localMediaCache';
import { IndexState, LocalIndexSnapshot } from './nlpTypes';

const INDEX_SCHEMA_VERSION = 1;
const STALE_MS = 12 * 3600_000;

export interface IndexedDocRecord {
  id: string;
  haystack: string;
  kind: 'photo' | 'video' | 'document' | 'other';
  takenMs: number;
  uploadedMs: number;
  sizeBytes: number;
  isBackedUp: boolean;
}

function computeChecksum(entries: FileEntry[]): string {
  let h = 2166136261;
  for (const e of entries) {
    const str = `${e.entryId || ''}:${e.modifiedAt || ''}:${e.size || 0}`;
    for (let i = 0; i < str.length; i++) {
      h ^= str.charCodeAt(i);
      h = Math.imul(h, 16777619);
    }
  }
  return (h >>> 0).toString(16);
}

export class LocalIndexManager {
  private snapshot: LocalIndexSnapshot = {
    schemaVersion: INDEX_SCHEMA_VERSION,
    state: 'not_initialized',
    totalEntries: 0,
    indexedEntries: 0,
    lastIndexedAt: 0,
    checksum: '',
    lastError: null,
  };

  getStatus(): LocalIndexSnapshot {
    if (this.snapshot.state === 'up_to_date' && Date.now() - this.snapshot.lastIndexedAt > STALE_MS) {
      return { ...this.snapshot, state: 'stale' };
    }
    return { ...this.snapshot };
  }

  async loadOrRecover(): Promise<{ status: LocalIndexSnapshot; docs: IndexedDocRecord[] }> {
    this.snapshot.state = 'initializing';
    try {
      const stored = await getIdbRecord<{ schemaVersion?: number; docs?: IndexedDocRecord[]; checksum?: string; lastIndexedAt?: number }>(
        'intelligence_index',
        'media_index_snapshot'
      );
      if (!stored || stored.schemaVersion !== INDEX_SCHEMA_VERSION || !Array.isArray(stored.docs)) {
        this.snapshot.state = 'not_initialized';
        return { status: this.getStatus(), docs: [] };
      }
      this.snapshot = {
        schemaVersion: INDEX_SCHEMA_VERSION,
        state: Date.now() - Number(stored.lastIndexedAt || 0) > STALE_MS ? 'stale' : 'up_to_date',
        totalEntries: stored.docs.length,
        indexedEntries: stored.docs.length,
        lastIndexedAt: Number(stored.lastIndexedAt || 0),
        checksum: String(stored.checksum || ''),
        lastError: null,
      };
      return { status: this.getStatus(), docs: stored.docs };
    } catch (err) {
      this.snapshot.state = 'recovering';
      this.snapshot.lastError = err instanceof Error ? err.message : 'Index recovery triggered';
      await putIdbRecord('intelligence_index', 'media_index_snapshot', null);
      this.snapshot.state = 'not_initialized';
      return { status: this.getStatus(), docs: [] };
    }
  }

  async incrementalSync(entries: FileEntry[], enabled = true): Promise<LocalIndexSnapshot> {
    if (!enabled) {
      this.snapshot.state = 'disabled';
      return this.getStatus();
    }
    this.snapshot.state = 'indexing';
    this.snapshot.totalEntries = entries.length;

    const checksum = computeChecksum(entries);
    if (this.snapshot.checksum === checksum && this.snapshot.indexedEntries === entries.length && this.snapshot.lastIndexedAt > 0) {
      this.snapshot.state = 'up_to_date';
      return this.getStatus();
    }

    const docs: IndexedDocRecord[] = entries.map((e) => {
      const ext = (e.name || '').toLowerCase().split('.').pop() || '';
      const mc = (e.mimeCategory || '').toLowerCase();
      const kind: IndexedDocRecord['kind'] =
        e.mediaKind === 'photo' || mc === 'image' || mc === 'photo'
          ? 'photo'
          : e.mediaKind === 'video' || mc === 'video'
          ? 'video'
          : e.mediaKind === 'document' || mc === 'document' || ext === 'pdf'
          ? 'document'
          : 'other';
      const isBackedUp = Boolean(
        (e.driveFileId && e.storageBackend !== 'staged') || e.inDrive || e.inCloudCache || e.hasVideoCache
      );
      return {
        id: e.entryId || e.relativePath || '',
        haystack: [e.name, e.relativePath, e.locationLabel, e.cameraModel, e.takenAt?.slice(0, 10), ...(e.aiTags || [])]
          .filter(Boolean)
          .join(' ')
          .toLowerCase(),
        kind,
        takenMs: new Date(e.takenAt || e.modifiedAt || 0).getTime() || 0,
        uploadedMs: new Date(e.modifiedAt || 0).getTime() || 0,
        sizeBytes: Number(e.plainSize || e.size || 0),
        isBackedUp,
      };
    });

    const now = Date.now();
    await putIdbRecord('intelligence_index', 'media_index_snapshot', {
      schemaVersion: INDEX_SCHEMA_VERSION,
      docs,
      checksum,
      lastIndexedAt: now,
    });

    this.snapshot = {
      schemaVersion: INDEX_SCHEMA_VERSION,
      state: 'up_to_date',
      totalEntries: entries.length,
      indexedEntries: docs.length,
      lastIndexedAt: now,
      checksum,
      lastError: null,
    };
    return this.getStatus();
  }

  async rebuild(entries: FileEntry[]): Promise<LocalIndexSnapshot> {
    this.snapshot.state = 'rebuilding';
    this.snapshot.checksum = '';
    return this.incrementalSync(entries, true);
  }

  setState(next: IndexState, error: string | null = null): LocalIndexSnapshot {
    this.snapshot.state = next;
    this.snapshot.lastError = error;
    return this.getStatus();
  }
}

export const sharedLocalIndexManager = new LocalIndexManager();
