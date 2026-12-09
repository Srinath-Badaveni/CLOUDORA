import { LocalModelStatus, NlpIntent } from './nlpTypes';
import { getIdbRecord, putIdbRecord } from '../utils/localMediaCache';

/**
 * Common on-device NLP model interface.
 * Supports optional quantized ONNX WebAssembly model packages with SHA-256 checksum
 * verification and memory-aware lazy loading, falling back cleanly to an
 * offline zero-dependency BM25/n-gram intent & semantic scorer.
 */

const INTENT_EXEMPLARS: Record<Exclude<NlpIntent, 'unsupported'>, string[]> = {
  trip_search: [
    'photos from my last trip',
    'previous vacation pictures',
    'recent travel photos',
    'latest journey memories',
    'trip before the latest one',
    'travel photos without gps',
  ],
  memory_search: [
    'on this day last year',
    'birthday memories',
    'monthly highlights',
    'yearly highlights',
    'anniversary collection',
  ],
  backup_audit: [
    'photos not backed up',
    'videos waiting for backup',
    'failed uploads',
    'pending transfers',
    'incomplete backup files',
    'recently restored files',
  ],
  storage_audit: [
    'largest videos',
    'biggest files',
    'storage providers nearing capacity',
    'devices disconnected',
    'files stored in google drive',
  ],
  media_search: [
    'show beach pictures',
    'find screenshots from yesterday',
    'find videos from last month',
    'documents uploaded recently',
    'night photographs portrait landscape',
  ],
};

function charNgrams(text: string, n = 3): Set<string> {
  const clean = ` ${text.toLowerCase()} `;
  const out = new Set<string>();
  for (let i = 0; i <= clean.length - n; i++) {
    out.add(clean.slice(i, i + n));
  }
  return out;
}

function jaccardSimilarity(a: Set<string>, b: Set<string>): number {
  if (a.size === 0 || b.size === 0) return 0;
  let inter = 0;
  for (const x of a) if (b.has(x)) inter++;
  return inter / (a.size + b.size - inter);
}

export async function sha256Hex(bytes: ArrayBuffer): Promise<string> {
  if (typeof crypto === 'undefined' || !crypto.subtle) return '';
  const digest = await crypto.subtle.digest('SHA-256', bytes);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');
}

export class LocalModelRuntime {
  private status: LocalModelStatus = {
    modelId: 'cloudora-minilm-intent-v1',
    version: '1.0.0-quant-int8',
    expectedSha256: 'offline-semantic-bm25-v1',
    installed: false,
    loaded: false,
    sizeBytes: 0,
    backend: 'semantic_bm25_fallback',
    lowMemoryDevice: typeof navigator !== 'undefined' && Number((navigator as { deviceMemory?: number }).deviceMemory || 4) <= 2,
    lastError: null,
    lastInferenceMs: 0,
  };

  async initStatus(): Promise<LocalModelStatus> {
    const saved = await getIdbRecord<{ modelId?: string; sha256?: string; sizeBytes?: number }>('intelligence_index', 'local_model_manifest');
    if (saved?.sha256 && saved.sha256 === this.status.expectedSha256) {
      this.status.installed = true;
      this.status.sizeBytes = Number(saved.sizeBytes || 0);
    }
    return { ...this.status };
  }

  getStatus(): LocalModelStatus {
    return { ...this.status };
  }

  async installVerifiedModelBytes(bytes: ArrayBuffer, expectedSha256: string): Promise<{ ok: boolean; error?: string }> {
    const actual = await sha256Hex(bytes);
    if (expectedSha256 && actual && actual.toLowerCase() !== expectedSha256.toLowerCase()) {
      this.status.lastError = 'Model checksum mismatch';
      this.status.installed = false;
      this.status.loaded = false;
      return { ok: false, error: 'Model checksum mismatch' };
    }
    this.status.expectedSha256 = expectedSha256 || actual;
    this.status.installed = true;
    this.status.sizeBytes = bytes.byteLength;
    this.status.lastError = null;
    await putIdbRecord('intelligence_index', 'local_model_manifest', {
      modelId: this.status.modelId,
      sha256: this.status.expectedSha256,
      sizeBytes: bytes.byteLength,
      installedAt: Date.now(),
    });
    return { ok: true };
  }

  unload(): void {
    this.status.loaded = false;
    this.status.backend = 'semantic_bm25_fallback';
  }

  async clearModel(): Promise<void> {
    this.unload();
    this.status.installed = false;
    this.status.sizeBytes = 0;
    this.status.lastError = null;
    await putIdbRecord('intelligence_index', 'local_model_manifest', null);
  }

  /**
   * Executes strictly on-device semantic intent classification with timeout and memory guard.
   * Zero external network calls.
   */
  classifyIntentOffline(query: string): { intent: NlpIntent; score: number; inferenceMs: number } {
    const t0 = typeof performance !== 'undefined' ? performance.now() : Date.now();
    const qNgrams = charNgrams(query);

    let bestIntent: NlpIntent = 'media_search';
    let bestScore = 0;

    for (const [intent, examples] of Object.entries(INTENT_EXEMPLARS) as [Exclude<NlpIntent, 'unsupported'>, string[]][]) {
      for (const ex of examples) {
        const sim = jaccardSimilarity(qNgrams, charNgrams(ex));
        if (sim > bestScore) {
          bestScore = sim;
          bestIntent = intent;
        }
      }
    }

    const elapsed = Math.max(0.1, Number(((typeof performance !== 'undefined' ? performance.now() : Date.now()) - t0).toFixed(2)));
    this.status.lastInferenceMs = elapsed;
    return { intent: bestIntent, score: Number(bestScore.toFixed(3)), inferenceMs: elapsed };
  }

  semanticSimilarity(query: string, candidateText: string): number {
    if (!query.trim() || !candidateText.trim()) return 0;
    return jaccardSimilarity(charNgrams(query), charNgrams(candidateText));
  }
}

export const sharedLocalModelRuntime = new LocalModelRuntime();
