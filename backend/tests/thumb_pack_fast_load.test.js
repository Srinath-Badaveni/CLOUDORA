import assert from 'node:assert/strict';
import http from 'node:http';
import crypto from 'node:crypto';
import sodium from 'libsodium-wrappers-sumo';

process.env.USE_INMEMORY_DB = 'true';
process.env.NODE_ENV = 'test';
process.env.SESSION_SECRET = 'test-thumb-pack-fast-load-secret';

await sodium.ready;

const { createAppServer } = await import('../src/index.js');
const { col } = await import('../src/db/mongo.js');

// Start a local mock Google Drive download server or intercept fetch for pack download tests
let upstreamFetchCount = 0;
const mockPackId = 'mock_pack_drive_id_001';
const sampleThumbA = Buffer.from('CIPHER_THUMB_ALPHA_001', 'utf8');
const sampleThumbB = Buffer.from('CIPHER_THUMB_BETA_002', 'utf8');
const combinedPackBytes = Buffer.concat([sampleThumbA, sampleThumbB]);

const origFetch = globalThis.fetch;
globalThis.fetch = async (url, init = {}) => {
  const urlStr = String(url);
  if (urlStr.includes(`files/${encodeURIComponent(mockPackId)}`)) {
    upstreamFetchCount += 1;
    return new Response(combinedPackBytes, {
      status: 200,
      headers: { 'Content-Type': 'application/octet-stream' },
    });
  }
  return origFetch(url, init);
};

const { server } = await createAppServer();
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const port = server.address().port;
const baseUrl = `http://127.0.0.1:${port}`;

try {
  // 1. Register two users (owner + attacker) and pair owner's agent device
  const regRes = await origFetch(`${baseUrl}/api/auth/register`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      email: 'pack-owner@cloudora.test',
      password: 'StrongPassword!42',
      displayName: 'Pack Owner',
    }),
  });
  assert.equal(regRes.status, 201);
  const ownerCookie = regRes.headers.get('set-cookie').split(';')[0];
  const meRes = await origFetch(`${baseUrl}/api/auth/me`, { headers: { Cookie: ownerCookie } });
  const meData = await meRes.json();
  const ownerUserId = meData.user.id;

  // Seed a second non-owner user reusing owner's argon2 hash and log in as them to test cross-user isolation
  const usersCol = await col('users');
  const ownerDoc = await usersCol.findOne({ id: ownerUserId });
  await usersCol.insertOne({
    id: crypto.randomUUID(),
    email: 'pack-attacker@cloudora.test',
    display_name: 'Other User',
    password_hash: ownerDoc.password_hash,
    role: 'user',
    totp_enabled: false,
    totp_secret_enc: null,
    failed_login_attempts: 0,
    locked_until: null,
    created_at: new Date(),
  });
  const loginAttacker = await origFetch(`${baseUrl}/api/auth/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      email: 'pack-attacker@cloudora.test',
      password: 'StrongPassword!42',
    }),
  });
  assert.equal(loginAttacker.status, 200);
  const attackerCookie = loginAttacker.headers.get('set-cookie').split(';')[0];

  const pairRes = await origFetch(`${baseUrl}/api/devices/pair`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: ownerCookie },
    body: JSON.stringify({ deviceName: 'Agent Phone' }),
  });
  assert.equal(pairRes.status, 201);
  const { code } = await pairRes.json();

  const compRes = await origFetch(`${baseUrl}/api/devices/complete-pairing`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ code, deviceName: 'Agent Phone' }),
  });
  assert.ok(compRes.ok);
  const { deviceId, deviceToken } = await compRes.json();

  // Seed mock Google Drive account for owner
  const drivesCol = await col('google_drive_accounts');
  await drivesCol.insertOne({
    id: 'drv_acc_pack_test',
    user_id: ownerUserId,
    email: 'packtest@gmail.com',
    enabled: true,
    mock_access_token: 'mock_token_123',
    priority: 1,
    total_bytes: 15 * 1024 * 1024 * 1024,
    used_bytes: 0,
  });

  // 2. Register 2 client-style entries (no thumbnails yet) + 1 system thumbpack record via batch
  const entryA = `client_photo_${crypto.randomUUID()}`;
  const entryB = `client_photo_${crypto.randomUUID()}`;
  const t0 = Date.now() - 1000;

  const batchRes = await origFetch(`${baseUrl}/api/files/e2ee/batch`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'x-device-id': deviceId,
      'x-device-token': deviceToken,
    },
    body: JSON.stringify({
      deviceId,
      volumeKey: 'internal',
      items: [
        {
          isDir: false,
          entryId: entryA,
          parentId: 'root',
          relativePath: `.cloudora-vault/${entryA}.clde2`,
          encryptionVersion: 'e2ee-v3',
          wrappedFek: 'wrapA',
          keyWrapNonce: 'nonceA',
          vaultId: 'vault_photos',
          encryptedMeta: 'metaA',
          mediaKind: 'photo',
          size: 1024,
          plainSize: 1000,
          modifiedAt: '2026-10-01T10:00:00.000Z',
        },
        {
          isDir: false,
          entryId: entryB,
          parentId: 'root',
          relativePath: `.cloudora-vault/${entryB}.clde2`,
          encryptionVersion: 'e2ee-v3',
          wrappedFek: 'wrapB',
          keyWrapNonce: 'nonceB',
          vaultId: 'vault_photos',
          encryptedMeta: 'metaB',
          mediaKind: 'photo',
          size: 2048,
          plainSize: 2000,
          modifiedAt: '2026-10-02T10:00:00.000Z',
        },
      ],
    }),
  });
  assert.equal(batchRes.status, 201);

  // 3. Commit batched client thumbnails pointing into shared Google Drive pack
  const commitThumbRes = await origFetch(`${baseUrl}/api/files/thumbnail`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: ownerCookie },
    body: JSON.stringify({
      deviceId,
      volumeKey: 'internal',
      driveAccountId: 'drv_acc_pack_test',
      thumbPackDriveId: mockPackId,
      packSize: combinedPackBytes.length,
      packItems: [
        { entryId: entryA, offset: 0, length: sampleThumbA.length },
        { entryId: entryB, offset: sampleThumbA.length, length: sampleThumbB.length },
      ],
    }),
  });
  assert.equal(commitThumbRes.status, 201);

  // 4. Verify timeline exposes pack coordinates & excludes __thumbpack system rows
  const tlRes = await origFetch(`${baseUrl}/api/photos/timeline?limit=50`, {
    headers: { Cookie: ownerCookie },
  });
  assert.equal(tlRes.status, 200);
  const tlJson = await tlRes.json();
  assert.equal(tlJson.items.length, 2);
  const dtoA = tlJson.items.find((x) => x.entryId === entryA);
  const dtoB = tlJson.items.find((x) => x.entryId === entryB);
  assert.ok(dtoA && dtoB);
  assert.equal(dtoA.thumbPackDriveId, mockPackId);
  assert.equal(dtoA.thumbOffset, 0);
  assert.equal(dtoA.thumbLength, sampleThumbA.length);
  assert.equal(dtoB.thumbPackDriveId, mockPackId);
  assert.equal(dtoB.thumbOffset, sampleThumbA.length);
  assert.equal(dtoB.thumbLength, sampleThumbB.length);

  // 5. Verify months aggregation returns exact counts & excludes __thumbpack
  const monthsRes = await origFetch(`${baseUrl}/api/photos/timeline/months`, {
    headers: { Cookie: ownerCookie },
  });
  assert.equal(monthsRes.status, 200);
  const monthsJson = await monthsRes.json();
  assert.equal(monthsJson.total, 2);
  assert.equal(monthsJson.months.length, 1);
  assert.equal(monthsJson.months[0].month, '2026-10');
  assert.equal(monthsJson.months[0].photoCount, 2);

  // 6. Verify GET /api/files/thumb-pack/:packId fetches upstream ONCE and serves from Render LRU on subsequent hits
  assert.equal(upstreamFetchCount, 0);
  const [p1, p2, sliceB] = await Promise.all([
    origFetch(`${baseUrl}/api/files/thumb-pack/${mockPackId}`, { headers: { Cookie: ownerCookie } }),
    origFetch(`${baseUrl}/api/files/thumb-pack/${mockPackId}`, { headers: { Cookie: ownerCookie } }),
    origFetch(`${baseUrl}/api/files/thumb-pack/${mockPackId}?offset=${sampleThumbA.length}&length=${sampleThumbB.length}`, {
      headers: { Cookie: ownerCookie },
    }),
  ]);
  assert.equal(p1.status, 200);
  assert.equal(p2.status, 200);
  assert.equal(sliceB.status, 200);
  const buf1 = Buffer.from(await p1.arrayBuffer());
  const buf2 = Buffer.from(await p2.arrayBuffer());
  const bufSliceB = Buffer.from(await sliceB.arrayBuffer());
  assert.deepEqual(buf1, combinedPackBytes);
  assert.deepEqual(buf2, combinedPackBytes);
  assert.deepEqual(bufSliceB, sampleThumbB);
  assert.equal(upstreamFetchCount, 1, 'Expected single-flight + LRU cache to hit upstream Google Drive only once');

  // Repeat request should still hit LRU (upstreamFetchCount stays 1)
  const p3 = await origFetch(`${baseUrl}/api/files/thumb-pack/${mockPackId}`, { headers: { Cookie: ownerCookie } });
  assert.equal(p3.status, 200);
  assert.equal(upstreamFetchCount, 1);

  // Security: another user cannot fetch owner's thumb-pack
  const attackRes = await origFetch(`${baseUrl}/api/files/thumb-pack/${mockPackId}`, {
    headers: { Cookie: attackerCookie },
  });
  assert.equal(attackRes.status, 404);

  // 7. Verify POST /api/files/thumb-packs/tickets
  const ticketsRes = await origFetch(`${baseUrl}/api/files/thumb-packs/tickets`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: ownerCookie },
    body: JSON.stringify({ packIds: [mockPackId, 'non_existent_pack'] }),
  });
  assert.equal(ticketsRes.status, 200);
  const ticketsJson = await ticketsRes.json();
  assert.ok(ticketsJson.packs[mockPackId]);
  assert.equal(ticketsJson.packs[mockPackId].driveFileId, mockPackId);
  assert.equal(ticketsJson.packs.non_existent_pack, undefined);

  // 8. Verify GET /api/files/changes delta sync + soft delete
  const ch1Res = await origFetch(`${baseUrl}/api/files/changes?since=${t0}`, {
    headers: { Cookie: ownerCookie },
  });
  assert.equal(ch1Res.status, 200);
  const ch1Json = await ch1Res.json();
  assert.equal(ch1Json.items.length, 2);
  assert.equal(ch1Json.removedIds.length, 0);

  const watermark = ch1Json.serverTimeMs;
  const chEmptyRes = await origFetch(`${baseUrl}/api/files/changes?since=${watermark}`, {
    headers: { Cookie: ownerCookie },
  });
  const chEmptyJson = await chEmptyRes.json();
  assert.equal(chEmptyJson.items.length, 0);

  // Soft-delete entryA -> should appear in removedIds after watermark
  await origFetch(`${baseUrl}/api/photos/batch-flags`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: ownerCookie },
    body: JSON.stringify({ entryIds: [entryA], isDeleted: true }),
  });
  const chDelRes = await origFetch(`${baseUrl}/api/files/changes?since=${watermark}`, {
    headers: { Cookie: ownerCookie },
  });
  const chDelJson = await chDelRes.json();
  assert.ok(chDelJson.removedIds.includes(entryA));

  console.log('ALL THUMB PACK & FAST LOAD TESTS PASSED');
} catch (err) {
  console.error('TEST FAILED:', err);
  process.exitCode = 1;
} finally {
  globalThis.fetch = origFetch;
  server.closeAllConnections?.();
  await new Promise((resolve) => server.close(resolve));
  process.exit(process.exitCode || 0);
}
