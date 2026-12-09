import assert from 'node:assert/strict';
import fs from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const require = createRequire(import.meta.url);
const ts = require('../node_modules/typescript/lib/typescript.js');

const scratchDir = path.resolve('./.tmp_nlp_test');
fs.mkdirSync(scratchDir, { recursive: true });

// Minimal shims for indexedDB-backed modules so engine runs cleanly in Node without browser globals
const tsFiles = [
  'src/intelligence/typoAndSynonyms.ts',
  'src/intelligence/conversationalContext.ts',
  'src/intelligence/localModelRuntime.ts',
  'src/intelligence/localIndexManager.ts',
  'src/intelligence/intelligenceEngine.ts',
  'src/intelligence/nlQueryParser.ts',
];

fs.mkdirSync(path.join(scratchDir, 'utils'), { recursive: true });
fs.mkdirSync(path.join(scratchDir, 'intelligence'), { recursive: true });
fs.writeFileSync(
  path.join(scratchDir, 'utils/localMediaCache.js'),
  `
  const mem = new Map();
  export async function getIdbRecord(s, k) { return mem.get(s + ':' + k) ?? null; }
  export async function putIdbRecord(s, k, v) { mem.set(s + ':' + k, v); }
  export async function getCachedVisualTags() { return null; }
  export async function putCachedVisualTags() {}
  export async function getCachedBriefing() { return null; }
  export async function putCachedBriefing() {}
  export async function clearIntelligenceIdbCache() { mem.clear(); }
  `,
  'utf8'
);

for (const rel of tsFiles) {
  const src = fs.readFileSync(path.resolve(rel), 'utf8');
  let js = ts.transpileModule(src, {
    compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  js = js.replace(/from\s+'(\.[^']+)'/g, (_, p) => `from '${p}.js'`);
  js = js.replace(/from\s+'\.\.\/types\.js'/g, `from '../types.js'`);
  const outPath = path.join(scratchDir, rel.replace(/^src\//, '').replace(/\.ts$/, '.js'));
  fs.writeFileSync(outPath, js, 'utf8');
}
fs.writeFileSync(path.join(scratchDir, 'types.js'), 'export {};', 'utf8');

try {
  const engine = await import(pathToFileURL(path.join(scratchDir, 'intelligence/intelligenceEngine.js')).href);
  const ctxMod = await import(pathToFileURL(path.join(scratchDir, 'intelligence/conversationalContext.js')).href);
  const modelMod = await import(pathToFileURL(path.join(scratchDir, 'intelligence/localModelRuntime.js')).href);
  const idxMod = await import(pathToFileURL(path.join(scratchDir, 'intelligence/localIndexManager.js')).href);

  const now = new Date('2026-12-09T12:00:00Z');

  // 1. Typos, abbreviations & visual synonyms
  const pTypo = engine.buildSearchPlan('shw bech pics frm yday', { now });
  assert.ok(pTypo.corrections.length >= 2);
  assert.equal(pTypo.filters.kind, 'photo');
  assert.ok(pTypo.filters.visualCategories.includes('beaches'));
  assert.equal(pTypo.filters.fromDate, '2026-12-08');

  // 2. Compound filters + size threshold + negation
  const pComp = engine.buildSearchPlan('Show all videos from 2025 larger than 100 MB excluding screenshots', { now });
  assert.equal(pComp.filters.kind, 'video');
  assert.equal(pComp.filters.year, 2025);
  assert.equal(pComp.filters.minSizeBytes, 100 * 1024 * 1024);
  assert.equal(pComp.filters.excludeScreenshots, true);
  assert.equal(pComp.confidenceLevel, 'high');

  // 3. Multi-turn conversational search + follow-up + undo
  let ctx = ctxMod.createEmptyContext();
  const t1 = engine.buildSearchPlan('Show photos from my last trip', { now, context: ctx });
  assert.equal(t1.intent, 'trip_search');
  assert.equal(t1.filters.tripSelector, 'last');
  ctx = ctxMod.pushConversationTurn(ctx, 'Show photos from my last trip', t1.intent, t1.filters);

  const t2 = engine.buildSearchPlan('Only videos', { now, context: ctx });
  assert.equal(t2.usedFollowUpContext, true);
  assert.equal(t2.filters.kind, 'video');
  assert.equal(t2.filters.tripSelector, 'last');
  ctx = ctxMod.pushConversationTurn(ctx, 'Only videos', t2.intent, t2.filters);

  const t3 = engine.buildSearchPlan('Now show the previous trip', { now, context: ctx });
  assert.equal(t3.filters.tripSelector, 'previous');

  ctx = ctxMod.undoLastConversationTurn(ctx);
  assert.equal(ctx.turns.length, 1);
  assert.equal(ctx.turns[0].filters.kind, 'photo');

  // 4. Contradictory filters, invalid date range & unsupported privacy intents
  const contra = engine.buildSearchPlan('Show screenshots excluding screenshots', { now });
  assert.equal(contra.outcome, 'contradictory_filters');

  const badDates = engine.buildSearchPlan('Show photos between 2026-12-01 and 2025-01-01', { now });
  assert.equal(badDates.outcome, 'invalid_date_range');

  const face = engine.buildSearchPlan('Who is in my photos', { now });
  assert.equal(face.outcome, 'unsupported_intent');

  // 5. On-device model checksum verification + deterministic fallback
  const badModel = await modelMod.sharedLocalModelRuntime.installVerifiedModelBytes(new TextEncoder().encode('corrupted').buffer, '0000deadbeef');
  assert.equal(badModel.ok, false);
  const afterBad = engine.buildSearchPlan('Show photos not backed up', { now });
  assert.equal(afterBad.filters.backupState, 'unbacked_only');

  // 6. Local index lifecycle state machine & recovery
  const sampleEntries = [
    { entryId: 'e1', name: 'beach_trip.jpg', mediaKind: 'photo', size: 3_000_000, takenAt: '2026-11-20T10:00:00Z', modifiedAt: '2026-11-20T10:00:00Z', volumeKey: 'internal', isDir: false, encryptionVersion: 'e2ee-v2', storageBackend: 'agent', pinnedImportant: false },
    { entryId: 'e2', name: 'large_clip.mp4', mediaKind: 'video', size: 150_000_000, takenAt: '2025-05-01T10:00:00Z', modifiedAt: '2025-05-01T10:00:00Z', volumeKey: 'internal', isDir: false, encryptionVersion: 'e2ee-v2', storageBackend: 'gdrive', inDrive: true, pinnedImportant: false },
    { entryId: 'e3', name: 'Screenshot_1.png', mediaKind: 'photo', isScreenshot: true, size: 500_000, takenAt: '2026-12-08T10:00:00Z', modifiedAt: '2026-12-08T10:00:00Z', volumeKey: 'internal', isDir: false, encryptionVersion: 'e2ee-v2', storageBackend: 'agent', pinnedImportant: false },
  ];
  const idxSnap = await idxMod.sharedLocalIndexManager.incrementalSync(sampleEntries, true);
  assert.equal(idxSnap.state, 'up_to_date');
  assert.equal(idxSnap.indexedEntries, 3);

  const execRes = engine.executePlanLocally(sampleEntries, pComp, [], {});
  assert.equal(execRes.items.length, 1);
  assert.equal(execRes.items[0].entryId, 'e2');

  console.log('✅ All Advanced On-Device NLP, Multi-Turn Context, Model Fallback & Index Lifecycle Tests PASSED!');
} finally {
  fs.rmSync(scratchDir, { recursive: true, force: true });
}
