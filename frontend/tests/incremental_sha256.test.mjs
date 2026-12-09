import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const require = createRequire(import.meta.url);
const ts = require('../node_modules/typescript/lib/typescript.js');
const scratchDir = path.resolve('./.tmp_sha256_test');
fs.mkdirSync(scratchDir, { recursive: true });

try {
  const source = fs.readFileSync(path.resolve('src/utils/incrementalSha256.ts'), 'utf8');
  const compiled = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  const modulePath = path.join(scratchDir, 'incrementalSha256.js');
  fs.writeFileSync(modulePath, compiled, 'utf8');
  const { IncrementalSha256 } = await import(pathToFileURL(modulePath).href);
  const driveSource = fs.readFileSync(path.resolve('src/utils/googleDriveClient.ts'), 'utf8');
  const driveCompiled = ts.transpileModule(driveSource, {
    compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  const driveModulePath = path.join(scratchDir, 'googleDriveClient.js');
  fs.writeFileSync(driveModulePath, driveCompiled, 'utf8');
  const { uploadToDriveResumable } = await import(pathToFileURL(driveModulePath).href);

  const vectors = [
    new Uint8Array(),
    new TextEncoder().encode('abc'),
    ...Array.from({ length: 11 }, (_, i) =>
      Uint8Array.from({ length: 55 + i }, (_value, index) => (index * 17 + 3) & 0xff)
    ),
    Uint8Array.from({ length: 1_000_003 }, (_, i) => (i * 31 + 7) & 0xff),
  ];
  for (const input of vectors) {
    const hasher = new IncrementalSha256();
    for (let offset = 0; offset < input.length; offset += 997) {
      hasher.update(input.subarray(offset, Math.min(input.length, offset + 997)));
    }
    const expected = createHash('sha256').update(input).digest('hex');
    assert.equal(hasher.digestHex(), expected);
  }

  const originalFetch = globalThis.fetch;
  const ranges = [];
  class TrackingBlob extends Blob {
    async arrayBuffer() {
      throw new Error('Resumable upload must not read the entire Blob');
    }
  }
  globalThis.fetch = async (_url, init) => {
    ranges.push(new Headers(init.headers).get('Content-Range'));
    return ranges.length === 1
      ? { status: 308, ok: false }
      : { status: 200, ok: true, json: async () => ({ id: 'drive-file' }) };
  };
  try {
    const blob = new TrackingBlob([new Uint8Array(4 * 1024 * 1024), new Uint8Array(27)]);
    const uploaded = await uploadToDriveResumable('https://drive.example/session', blob);
    assert.equal(uploaded.id, 'drive-file');
    assert.deepEqual(ranges, [
      'bytes 0-4194303/4194331',
      'bytes 4194304-4194330/4194331',
    ]);
  } finally {
    globalThis.fetch = originalFetch;
  }

  console.log('Incremental SHA-256 and bounded Drive upload tests passed.');
} finally {
  fs.rmSync(scratchDir, { recursive: true, force: true });
}
