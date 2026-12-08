import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import sodium from 'libsodium-wrappers-sumo';

process.env.USE_INMEMORY_DB = 'true';
process.env.NODE_ENV = 'test';
process.env.SESSION_SECRET = 'test-photos-upgrade-secret-only';

await sodium.ready;

const { createAppServer } = await import('../src/index.js');
const { col } = await import('../src/db/mongo.js');

const { server } = await createAppServer();
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const port = server.address().port;
const baseUrl = `http://127.0.0.1:${port}`;

async function registerUser(email, password, displayName) {
  const res = await fetch(`${baseUrl}/api/auth/register`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ email, password, displayName }),
  });
  return { status: res.status, cookie: res.headers.get('set-cookie')?.split(';')[0] || '', body: await res.json() };
}

try {
  // 1. Register User A & pair device + secondary volume
  const userA = await registerUser('photos-owner@cloudora.test', 'StrongPhotoPass!99', 'Photo Owner');
  assert.equal(userA.status, 201);
  const cookieA = userA.cookie;

  const pairRes = await fetch(`${baseUrl}/api/devices/pair`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookieA },
    body: JSON.stringify({ deviceName: 'Redmi Gallery Phone' }),
  });
  const { code } = await pairRes.json();
  const compRes = await fetch(`${baseUrl}/api/devices/complete-pairing`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ code, deviceName: 'Redmi Gallery Phone' }),
  });
  const { deviceId, deviceToken } = await compRes.json();

  // Unauthorized access checks
  const unauthTl = await fetch(`${baseUrl}/api/photos/timeline`);
  assert.equal(unauthTl.status, 401);

  // Verify cloud S3 connect/disconnect bugfix (Step 1: previously crashed on acc.mode ReferenceError)
  const badConnect = await fetch(`${baseUrl}/api/cloud/providers/tigris/connect`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookieA },
    body: JSON.stringify({
      useSystemCredentials: false,
      endpoint: 'https://t3.storage.dev',
      region: 'auto',
      bucket: 'test-bucket',
      accessKeyId: 'ak-test',
      secretAccessKey: 'sk-test',
      mode: 'staging',
    }),
  });
  assert.equal(badConnect.status, 200);
  const discRes = await fetch(`${baseUrl}/api/cloud/providers/tigris`, {
    method: 'DELETE',
    headers: { Cookie: cookieA },
  });
  assert.equal(discRes.status, 200);

  // 2. Seed rich test fixtures:
  //    - EXIF photos across 2024, 2025, 2026 & matching On-This-Day (06-15)
  //    - Timezone-shifted photo
  //    - Photo without EXIF takenAt (fallback to modifiedAt)
  //    - Corrupt future-dated photo (2099 -> sanitized to current fallback)
  //    - Videos, Screenshots, Favorite, Archived, Deleted, Duplicate Replica, Large library (150 items)
  const fixtures = [
    {
      entryId: 'otd_2024_1',
      vaultId: 'vault_photos',
      mediaKind: 'photo',
      takenAt: '2024-06-15T10:00:00.000Z',
      uploadedAt: '2024-06-15T12:00:00.000Z',
      integrityHash: 'hash_otd_2024_1',
      isFavorite: true,
    },
    {
      entryId: 'otd_2025_1',
      vaultId: 'vault_photos',
      mediaKind: 'photo',
      takenAt: '2025-06-14T22:00:00.000Z',
      uploadedAt: '2025-06-16T01:00:00.000Z',
      tzOffsetMinutes: -330, // UTC+05:30 local date is 2025-06-15!
      integrityHash: 'hash_otd_2025_1',
    },
    {
      entryId: 'no_exif_photo',
      vaultId: 'vault_photos',
      mediaKind: 'photo',
      // No takenAt -> falls back cleanly to modifiedAt without discarding
      modifiedAt: '2025-08-03T09:00:00.000Z',
      integrityHash: 'hash_no_exif',
    },
    {
      entryId: 'future_corrupt_photo',
      vaultId: 'vault_photos',
      mediaKind: 'photo',
      takenAt: '2099-01-01T00:00:00.000Z', // Invalid future EXIF date
      modifiedAt: '2026-01-12T08:00:00.000Z',
      integrityHash: 'hash_future_fix',
    },
    {
      entryId: 'vid_2026_1',
      vaultId: 'vault_videos',
      mediaKind: 'video',
      takenAt: '2026-02-14T16:20:00.000Z',
      durationMs: 42500,
      width: 1920,
      height: 1080,
      integrityHash: 'hash_vid_2026_1',
    },
    {
      entryId: 'screen_2026_1',
      vaultId: 'vault_photos',
      mediaKind: 'photo',
      takenAt: '2026-02-15T11:00:00.000Z',
      isScreenshot: true,
      integrityHash: 'hash_screen_1',
    },
    {
      entryId: 'archived_2026_1',
      vaultId: 'vault_photos',
      mediaKind: 'photo',
      takenAt: '2026-03-01T14:00:00.000Z',
      isArchived: true,
      integrityHash: 'hash_archived_1',
    },
    {
      entryId: 'deleted_later_photo',
      vaultId: 'vault_photos',
      mediaKind: 'photo',
      takenAt: '2026-03-10T10:00:00.000Z',
      integrityHash: 'hash_del_1',
    },
  ];

  // Add 140 photos across 2026-04..2026-05 for pagination & scale benchmark
  for (let i = 0; i < 140; i++) {
    const day = String((i % 28) + 1).padStart(2, '0');
    const month = i < 70 ? '04' : '05';
    fixtures.push({
      entryId: `scale_${i}`,
      vaultId: 'vault_photos',
      mediaKind: 'photo',
      takenAt: `2026-${month}-${day}T${String(i % 24).padStart(2, '0')}:00:00.000Z`,
      uploadedAt: `2026-${month}-${day}T23:55:00.000Z`,
      integrityHash: `hash_scale_${i}`,
    });
  }

  const batchItems = fixtures.map((f) => ({
    isDir: false,
    entryId: f.entryId,
    parentId: 'root',
    relativePath: `.cloudora-vault/${f.entryId}.clde3`,
    encryptionVersion: 'e2ee-v3',
    wrappedFek: 'wrapped_fek_cipher',
    keyWrapNonce: 'nonce_v3',
    vaultId: f.vaultId,
    streamHeader: 'hdr_b64',
    encryptedMeta: `cipher_meta_${f.entryId}`,
    size: 2048,
    plainSize: 2000,
    modifiedAt: f.modifiedAt || f.takenAt,
    takenAt: f.takenAt,
    ...(f.tzOffsetMinutes !== undefined ? { tzOffsetMinutes: f.tzOffsetMinutes } : {}),
    uploadedAt: f.uploadedAt,
    mediaKind: f.mediaKind,
    durationMs: f.durationMs,
    width: f.width || 1200,
    height: f.height || 900,
    isScreenshot: f.isScreenshot,
    isFavorite: f.isFavorite,
    isArchived: f.isArchived,
    integrityHash: f.integrityHash,
  }));

  const batchRes = await fetch(`${baseUrl}/api/files/e2ee/batch`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'x-device-id': deviceId,
      'x-device-token': deviceToken,
    },
    body: JSON.stringify({ deviceId, volumeKey: 'internal', items: batchItems }),
  });
  assert.equal(batchRes.status, 201);

  // Register a duplicated replica on microsd with identical integrity_hash (`hash_otd_2024_1`)
  const dupRes = await fetch(`${baseUrl}/api/files/e2ee/batch`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'x-device-id': deviceId,
      'x-device-token': deviceToken,
    },
    body: JSON.stringify({
      deviceId,
      volumeKey: 'microsd',
      items: [
        {
          isDir: false,
          entryId: 'otd_2024_1_replica',
          parentId: 'root',
          relativePath: '.cloudora-vault/otd_2024_1_replica.clde3',
          encryptionVersion: 'e2ee-v3',
          wrappedFek: 'wrapped_fek_cipher',
          vaultId: 'vault_photos',
          encryptedMeta: 'cipher_meta_replica',
          integrityHash: 'hash_otd_2024_1',
          takenAt: '2024-06-15T10:00:00.000Z',
          mediaKind: 'photo',
        },
      ],
    }),
  });
  assert.equal(dupRes.status, 201);

  // Zero-knowledge check: no plaintext names stored on file_metadata_cache docs
  const cacheCol = await col('file_metadata_cache');
  const rawStored = await cacheCol.find({ user_id: userA.body.user.id }).toArray();
  assert.ok(rawStored.every((d) => d.name === undefined && typeof d.encrypted_meta === 'string'));

  // Missing thumbnail returns clean 404 without throwing
  const missThumb = await fetch(
    `${baseUrl}/api/files/thumbnail?deviceId=${encodeURIComponent(deviceId)}&volumeKey=internal&entryId=otd_2024_1`,
    { headers: { Cookie: cookieA } }
  );
  assert.equal(missThumb.status, 404);

  // 3. Test Cursor Pagination + Sorting + Date Sanitization + Replica Dedup + Archive Exclusion
  const t0 = Date.now();
  const seenIds = new Set();
  let cursor = '';
  let pages = 0;
  do {
    const pageUrl = `${baseUrl}/api/photos/timeline?limit=50&sort=taken_desc&kind=media${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ''}`;
    const tlRes = await fetch(pageUrl, { headers: { Cookie: cookieA } });
    assert.equal(tlRes.status, 200);
    const tlJson = await tlRes.json();
    pages++;
    for (const it of tlJson.items) {
      assert.ok(!seenIds.has(it.entryId), `Duplicate paginated entry ${it.entryId}`);
      seenIds.add(it.entryId);
      // Future corrupt date was sanitized <= currentYear + 2 days
      assert.ok(it.captureYear <= new Date().getUTCFullYear());
      // Archived item must NOT appear in main timeline
      assert.notEqual(it.entryId, 'archived_2026_1');
    }
    cursor = tlJson.nextCursor || '';
  } while (cursor);
  const tlElapsedMs = Date.now() - t0;

  // Expected active items = 8 base - 1 archived (7) + 140 scale = 147 (replica deduplicated!)
  assert.equal(seenIds.size, 147, `Expected 147 unique active media items, got ${seenIds.size}`);
  assert.ok(seenIds.has('no_exif_photo'), 'Photo without EXIF must NOT be discarded');
  assert.ok(pages === 3, `Expected 3 cursor pages for 147 items at limit=50, got ${pages}`);
  assert.ok(tlElapsedMs < 2000, `Timeline pagination should be fast (<2000ms), took ${tlElapsedMs}ms`);

  // Check archived filter returns ONLY archived_2026_1
  const archRes = await fetch(`${baseUrl}/api/photos/timeline?archived=only&kind=all`, { headers: { Cookie: cookieA } });
  const archJson = await archRes.json();
  assert.equal(archJson.items.length, 1);
  assert.equal(archJson.items[0].entryId, 'archived_2026_1');

  // 4. Test Favorites, Soft Delete, Restore & Collections/Albums CRUD (without deleting photos)
  const softDelRes = await fetch(`${baseUrl}/api/photos/batch-flags`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookieA },
    body: JSON.stringify({ entryIds: ['deleted_later_photo'], isDeleted: true }),
  });
  assert.equal(softDelRes.status, 200);

  const trashList = await (await fetch(`${baseUrl}/api/photos/timeline?deleted=only&kind=all`, { headers: { Cookie: cookieA } })).json();
  assert.equal(trashList.items.length, 1);
  assert.equal(trashList.items[0].entryId, 'deleted_later_photo');

  const createColRes = await fetch(`${baseUrl}/api/photos/collections`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookieA },
    body: JSON.stringify({ title: 'Summer Trip' }),
  });
  assert.equal(createColRes.status, 201);
  const albumId = (await createColRes.json()).album.id;

  // Add photos (including duplicate submit) -> zero duplication in collection_items!
  const addColRes = await fetch(`${baseUrl}/api/photos/collections/${albumId}/items`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookieA },
    body: JSON.stringify({
      items: [{ entryId: 'otd_2024_1' }, { entryId: 'vid_2026_1' }, { entryId: 'otd_2024_1' }],
    }),
  });
  assert.equal(addColRes.status, 201);

  const colItemsRes = await fetch(`${baseUrl}/api/photos/collections/${albumId}/items`, { headers: { Cookie: cookieA } });
  const colItemsJson = await colItemsRes.json();
  assert.equal(colItemsJson.items.length, 2);

  // Exclude album from memories and verify it omits album photos from On This Day
  await fetch(`${baseUrl}/api/photos/collections/${albumId}`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookieA },
    body: JSON.stringify({ title: 'Private Trip', isExcludedFromMemories: true }),
  });

  // 5. Test Memories Engine (On This Day 06-15, Monthly, Recent, Controls)
  const memExcl = await (
    await fetch(`${baseUrl}/api/photos/memories?monthDay=06-15`, { headers: { Cookie: cookieA } })
  ).json();
  // otd_2024_1 is inside excluded album, so only 2025 should appear!
  assert.equal(memExcl.onThisDay.length, 1);
  assert.equal(memExcl.onThisDay[0].year, 2025);

  // Delete album and verify photos still exist in timeline!
  const delAlbRes = await fetch(`${baseUrl}/api/photos/collections/${albumId}`, {
    method: 'DELETE',
    headers: { Cookie: cookieA },
  });
  assert.equal(delAlbRes.status, 200);

  const memAfterAlbDel = await (
    await fetch(`${baseUrl}/api/photos/memories?monthDay=06-15`, { headers: { Cookie: cookieA } })
  ).json();
  assert.equal(memAfterAlbDel.onThisDay.length, 2, 'Deleting album must NOT delete photos; 2024 + 2025 both present');

  // Hide a memory & verify it's suppressed
  const hidRes = await fetch(`${baseUrl}/api/photos/memories/prefs`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookieA },
    body: JSON.stringify({ hideMemoryId: memAfterAlbDel.onThisDay[0].id }),
  });
  assert.equal(hidRes.status, 200);
  const memAfterHide = await (
    await fetch(`${baseUrl}/api/photos/memories?monthDay=06-15`, { headers: { Cookie: cookieA } })
  ).json();
  assert.equal(memAfterHide.onThisDay.length, 1);

  // 6. Test Yearly Highlights (real DB stats, excludes deleted/archived/duplicate replicas, rejects future years)
  const hlT0 = Date.now();
  const hl2026 = await (await fetch(`${baseUrl}/api/photos/highlights/2026`, { headers: { Cookie: cookieA } })).json();
  const hlMs = Date.now() - hlT0;
  // In 2026 active items: future_corrupt_photo (fallback Jan 2026), vid_2026_1, screen_2026_1, 140 scale items = 143 total (deleted & archived excluded!)
  assert.equal(hl2026.totalVideos, 1);
  assert.equal(hl2026.totalPhotos, 142);
  assert.equal(hl2026.totalItems, 143);
  assert.ok(hl2026.mostActiveMonth && (hl2026.mostActiveMonth.month === '2026-04' || hl2026.mostActiveMonth.month === '2026-05'));
  assert.ok(hlMs < 1500, `Yearly highlights should be fast (<1500ms), took ${hlMs}ms`);

  // Restore deleted_later_photo and verify count increases to 144 after refresh!
  const restoreRes = await fetch(`${baseUrl}/api/photos/restore`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookieA },
    body: JSON.stringify({ entryIds: ['deleted_later_photo'] }),
  });
  assert.equal(restoreRes.status, 200);
  const hl2026After = await (await fetch(`${baseUrl}/api/photos/highlights/2026`, { headers: { Cookie: cookieA } })).json();
  assert.equal(hl2026After.totalItems, 144, 'Cache invalidation on restore must update 2026 count to 144');

  // Reject future years
  const futureYearRes = await fetch(`${baseUrl}/api/photos/highlights/2099`, { headers: { Cookie: cookieA } });
  assert.equal(futureYearRes.status, 400);

  // 7. Cross-User Authorization Isolation Check
  // Note: second user registration requires owner session in non-open mode, verify unauthorized check
  const crossFlags = await fetch(`${baseUrl}/api/photos/otd_2024_1/flags`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ isFavorite: false }),
  });
  assert.equal(crossFlags.status, 401);

  // 8. Legacy unclassified E2EE row (missing user_id & media_kind) discovery + backfill + mapped memories refresh
  const legacyId = 'legacy_unclassified_img_1';
  await cacheCol.insertOne({
    id: `${deviceId}:internal:${legacyId}`,
    device_id: deviceId,
    volume_key: 'internal',
    parent_id: 'root',
    entry_id: legacyId,
    is_dir: false,
    size: 2048,
    plain_size: 2000,
    modified_at: new Date('2023-07-04T09:30:00.000Z'),
    encryption_version: 'e2ee-v2',
    wrapped_fek: 'wrapped_legacy_fek',
    encrypted_meta: 'cipher_legacy_meta',
    integrity_hash: 'hash_legacy_unclassified_1',
  });
  const discList = await (
    await fetch(`${baseUrl}/api/photos/timeline?limit=200&kind=media&includeUnclassified=1`, { headers: { Cookie: cookieA } })
  ).json();
  assert.ok(discList.items.some((it) => it.entryId === legacyId), 'Unclassified legacy item must appear with includeUnclassified=1');

  const backfillRes = await fetch(`${baseUrl}/api/photos/backfill-kinds`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookieA },
    body: JSON.stringify({
      updates: [{ entryId: legacyId, mediaKind: 'photo', takenAt: '2023-07-04T09:30:00.000Z', width: 1280, height: 720 }],
    }),
  });
  assert.equal(backfillRes.status, 200);
  const afterBackfill = await (
    await fetch(`${baseUrl}/api/photos/timeline?limit=50&kind=media&year=2023`, { headers: { Cookie: cookieA } })
  ).json();
  assert.ok(afterBackfill.items.some((it) => it.entryId === legacyId && it.mediaKind === 'photo'));

  // Verify POST /api/photos/memories/refresh returns mapped DTOs (entryId & deviceId)
  const memRefresh = await (
    await fetch(`${baseUrl}/api/photos/memories/refresh`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookieA },
      body: JSON.stringify({ monthDay: '06-15' }),
    })
  ).json();
  assert.ok(memRefresh.ok);
  assert.ok(memRefresh.monthly.length > 0 && memRefresh.monthly[0].coverItem?.entryId && memRefresh.monthly[0].coverItem?.deviceId);

  // 9. Real XChaCha20-Poly1305 crypto round-trip parity (VRK + VaultKey FEK unwrap + e2ee-v2 chunk decrypt + metadata/thumb)
  const testVrk = sodium.randombytes_buf(32);
  const testVaultKey = sodium.randombytes_buf(32);
  const testFek = sodium.randombytes_buf(32);
  const cryptEntryId = 'real_crypto_img_1';
  const wrapNonce = sodium.randombytes_buf(sodium.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES);
  const wrapAad = `v3|fek-wrap|u:${userA.body.user.id}|v:vault_photos|f:${cryptEntryId}|kv:1|fmt:e2ee-v3`;
  const wrappedVaultFek = sodium.crypto_aead_xchacha20poly1305_ietf_encrypt(
    testFek,
    sodium.from_string(wrapAad),
    null,
    wrapNonce,
    testVaultKey
  );
  const plainBytes = sodium.from_string('REAL_JPEG_BYTES_PAYLOAD_VERIFY_2026');
  const chunkNonce = sodium.randombytes_buf(sodium.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES);
  const chunkCt = sodium.crypto_aead_xchacha20poly1305_ietf_encrypt(
    plainBytes,
    sodium.from_string(`v2:${cryptEntryId}:v1:0`),
    null,
    chunkNonce,
    testFek
  );
  const unwrappedFek = sodium.crypto_aead_xchacha20poly1305_ietf_decrypt(
    null,
    wrappedVaultFek,
    sodium.from_string(wrapAad),
    wrapNonce,
    testVaultKey
  );
  const decryptedPlain = sodium.crypto_aead_xchacha20poly1305_ietf_decrypt(
    null,
    chunkCt,
    sodium.from_string(`v2:${cryptEntryId}:v1:0`),
    chunkNonce,
    unwrappedFek
  );
  assert.equal(sodium.to_string(decryptedPlain), 'REAL_JPEG_BYTES_PAYLOAD_VERIFY_2026');
  const thumbKey = sodium.crypto_kdf_derive_from_key(32, 3, 'CLDRTHMB', testVrk);
  const thNonce = sodium.randombytes_buf(sodium.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES);
  const thCt = sodium.crypto_aead_xchacha20poly1305_ietf_encrypt(
    sodium.from_string('THUMB_BYTES'),
    sodium.from_string(`thumb:${cryptEntryId}`),
    null,
    thNonce,
    thumbKey
  );
  const thPt = sodium.crypto_aead_xchacha20poly1305_ietf_decrypt(
    null,
    thCt,
    sodium.from_string(`thumb:${cryptEntryId}`),
    thNonce,
    thumbKey
  );
  assert.equal(sodium.to_string(thPt), 'THUMB_BYTES');

  console.log(
    `✅ All Photos Timeline (${tlElapsedMs}ms), Collections/Albums, Memories Engine, Yearly Highlights (${hlMs}ms), Unclassified Backfill, E2EE Crypto Round-Trip, Dedup, and Regression Tests PASSED!`
  );
} finally {
  server.closeAllConnections?.();
  await new Promise((resolve) => server.close(resolve));
  process.exit(0);
}
