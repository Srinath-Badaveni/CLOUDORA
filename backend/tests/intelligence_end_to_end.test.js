import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import sodium from 'libsodium-wrappers-sumo';

process.env.USE_INMEMORY_DB = 'true';
process.env.NODE_ENV = 'test';
process.env.SESSION_SECRET = 'test-intelligence-e2e-secret';

await sodium.ready;

const { createAppServer } = await import('../src/index.js');
const { col } = await import('../src/db/mongo.js');
const { runIntelligenceSweepForUser } = await import('../src/services/intelligence/scheduler.js');

const { server } = await createAppServer();
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const port = server.address().port;
const baseUrl = `http://127.0.0.1:${port}`;

async function api(path, { method = 'GET', cookie = '', body = undefined } = {}) {
  const headers = {};
  if (cookie) headers.Cookie = cookie;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const res = await fetch(`${baseUrl}${path}`, {
    method,
    headers,
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  let json = {};
  try {
    json = text ? JSON.parse(text) : {};
  } catch {
    json = { raw: text };
  }
  return { status: res.status, headers: res.headers, json };
}

try {
  // 1. Unauthorized checks
  const unauthDash = await api('/api/intelligence/dashboard');
  assert.equal(unauthDash.status, 401);

  // 2. Register user & pair offline device
  const reg = await api('/api/auth/register', {
    method: 'POST',
    body: {
      email: 'intelligence@cloudora.test',
      password: 'StrongIntellPassword!42',
      displayName: 'Intelligence Architect',
    },
  });
  assert.equal(reg.status, 201);
  const cookie = reg.headers.get('set-cookie')?.split(';')[0] || '';
  const userId = reg.json.user.id;
  assert.ok(cookie && userId);

  const pair = await api('/api/devices/pair', {
    method: 'POST',
    cookie,
    body: { deviceName: 'Pixel Storage Agent' },
  });
  assert.ok(pair.status === 200 || pair.status === 201);
  const comp = await api('/api/devices/complete-pairing', {
    method: 'POST',
    body: { code: pair.json.code, deviceName: 'Pixel Storage Agent' },
  });
  assert.ok(comp.status === 200 || comp.status === 201);
  const { deviceId, deviceToken } = comp.json;

  // 3. Seed realistic E2EE media catalog (backed-up + unbacked, large video, screenshots, last-year on-this-day, trip cluster)
  const vrk = sodium.randombytes_buf(32);
  const now = new Date();
  const lastYearDate = new Date(Date.UTC(now.getUTCFullYear() - 1, now.getUTCMonth(), now.getUTCDate(), 11, 30, 0));
  const tripStart = new Date('2025-11-10T09:00:00Z');
  const mmDd = `${String(now.getUTCMonth() + 1).padStart(2, '0')}-${String(now.getUTCDate()).padStart(2, '0')}`;

  function sealMeta(meta, entryId) {
    const metaKey = sodium.crypto_kdf_derive_from_key(32, 1, 'CLDRMETA', vrk);
    const nonce = sodium.randombytes_buf(sodium.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES);
    const ct = sodium.crypto_aead_xchacha20poly1305_ietf_encrypt(
      sodium.from_string(JSON.stringify(meta)),
      sodium.from_string(`meta:${entryId}`),
      null,
      nonce,
      metaKey
    );
    const packed = new Uint8Array(nonce.length + ct.length);
    packed.set(nonce);
    packed.set(ct, nonce.length);
    return Buffer.from(packed).toString('base64url');
  }

  const tripEntryIds = Array.from({ length: 7 }, (_, i) => `trip_entry_${i + 1}`);
  const batchItems = [
    // Unbacked photo from today
    {
      entryId: 'unbacked_photo_1',
      parentId: 'root',
      isDir: false,
      mediaKind: 'photo',
      size: 2_500_000,
      plainSize: 2_500_000,
      takenAt: now.toISOString(),
      modifiedAt: now.toISOString(),
      uploadedAt: now.toISOString(),
      encryptionVersion: 'e2ee-v2',
      keyVersion: 1,
      wrappedFek: 'wrapped_1',
      encryptedMeta: sealMeta({ name: 'IMG_UNBACKED.jpg', parentPath: '/DCIM', mimeCategory: 'image' }, 'unbacked_photo_1'),
    },
    // Large video (backed up via Video Cache)
    {
      entryId: 'large_video_1',
      parentId: 'root',
      isDir: false,
      mediaKind: 'video',
      size: 250_000_000,
      plainSize: 250_000_000,
      durationMs: 92_000,
      videoCacheProvider: 'gdrive',
      driveFileId: 'drive_vid_1',
      takenAt: now.toISOString(),
      modifiedAt: now.toISOString(),
      uploadedAt: now.toISOString(),
      encryptionVersion: 'e2ee-v2',
      keyVersion: 1,
      wrappedFek: 'wrapped_vid',
      encryptedMeta: sealMeta({ name: 'VID_CONCERT_4K.mp4', parentPath: '/Movies', mimeCategory: 'video' }, 'large_video_1'),
    },
    // Last year On This Day photo
    {
      entryId: 'on_this_day_last_year',
      parentId: 'root',
      isDir: false,
      mediaKind: 'photo',
      size: 1_800_000,
      plainSize: 1_800_000,
      driveFileId: 'drive_otd_1',
      takenAt: lastYearDate.toISOString(),
      modifiedAt: lastYearDate.toISOString(),
      uploadedAt: lastYearDate.toISOString(),
      encryptionVersion: 'e2ee-v2',
      keyVersion: 1,
      wrappedFek: 'wrapped_otd',
      encryptedMeta: sealMeta({ name: 'OTD_BIRTHDAY.jpg', parentPath: '/DCIM', mimeCategory: 'image' }, 'on_this_day_last_year'),
    },
    // Screenshot
    {
      entryId: 'shot_1',
      parentId: 'root',
      isDir: false,
      mediaKind: 'photo',
      isScreenshot: true,
      size: 420_000,
      plainSize: 420_000,
      cloudCacheKey: 'cache_shot_1',
      takenAt: now.toISOString(),
      modifiedAt: now.toISOString(),
      uploadedAt: now.toISOString(),
      encryptionVersion: 'e2ee-v2',
      keyVersion: 1,
      wrappedFek: 'wrapped_shot',
      encryptedMeta: sealMeta({ name: 'Screenshot_2026.png', parentPath: '/Screenshots', mimeCategory: 'image' }, 'shot_1'),
    },
    // 7-photo multi-day temporal trip cluster (Nov 10–13 2025)
    ...tripEntryIds.map((eid, idx) => {
      const d = new Date(tripStart.getTime() + idx * 14 * 3600_000);
      return {
        entryId: eid,
        parentId: 'root',
        isDir: false,
        mediaKind: idx === 6 ? 'video' : 'photo',
        size: 3_100_000,
        plainSize: 3_100_000,
        driveFileId: `drive_${eid}`,
        takenAt: d.toISOString(),
        modifiedAt: d.toISOString(),
        uploadedAt: d.toISOString(),
        encryptionVersion: 'e2ee-v2',
        keyVersion: 1,
        wrappedFek: `wrapped_${eid}`,
        encryptedMeta: sealMeta({ name: `TRIP_${idx + 1}.jpg`, parentPath: '/Trips', mimeCategory: 'image' }, eid),
      };
    }),
  ];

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

  // Mark backed-up cloud coordinates on backed-up test items
  const metaCol = await col('file_metadata_cache');
  await metaCol.updateOne({ entry_id: 'shot_1', user_id: userId }, { $set: { cloud_cache_key: 'cache_shot_1' } });
  await metaCol.updateOne({ entry_id: 'large_video_1', user_id: userId }, { $set: { drive_file_id: 'drive_vid_1' } });
  await metaCol.updateOne({ entry_id: 'on_this_day_last_year', user_id: userId }, { $set: { drive_file_id: 'drive_otd_1' } });

  // Confirm activity hook fired automatically for batch_registered
  const actAfterUpload = await api('/api/intelligence/activity?category=upload');
  assert.equal(actAfterUpload.status, 401); // sanity check auth
  const actAuthed = await api('/api/intelligence/activity?category=upload', { cookie });
  assert.equal(actAuthed.status, 200);
  assert.ok(actAuthed.json.items.some((e) => e.action === 'batch_registered' && e.count === batchItems.length));

  // 4. Storage Guardian: simulate critical Drive quota (96%), reauth account, offline device + pending delivery job
  const gdriveCol = await col('google_drive_accounts');
  await gdriveCol.insertOne({
    id: 'gd_full_1',
    user_id: userId,
    email: 'full-drive@cloudora.test',
    enabled: true,
    mode: 'lru_cache',
    status: 'connected',
    limit_bytes: 1000,
    reserved_scratch_bytes: 960,
  });
  await gdriveCol.insertOne({
    id: 'gd_reauth_2',
    user_id: userId,
    email: 'expired-drive@cloudora.test',
    enabled: true,
    mode: 'lru_cache',
    status: 'reauth_required',
    limit_bytes: 1000,
    reserved_scratch_bytes: 100,
  });
  const jobsCol = await col('delivery_jobs');
  await jobsCol.insertOne({
    id: 'job_pending_offline',
    user_id: userId,
    dest_device_id: deviceId,
    file_id: 'unbacked_photo_1',
    provider: 'gdrive',
    status: 'WAITING_FOR_AGENT',
    created_at: new Date(Date.now() - 45 * 60_000),
    updated_at: new Date(Date.now() - 45 * 60_000),
  });

  const guardian = await api('/api/intelligence/guardian', { cookie });
  assert.equal(guardian.status, 200);
  assert.equal(guardian.json.overallStatus, 'critical');
  assert.ok(guardian.json.findings.some((f) => f.type === 'auth_expired'));
  assert.ok(guardian.json.findings.some((f) => f.type === 'capacity_critical'));
  assert.ok(guardian.json.findings.some((f) => f.type === 'agent_offline_backlog'));
  assert.equal(guardian.json.backlog.pendingJobs, 1);

  // 5. Notification Engine + Deduplication + Interaction
  await runIntelligenceSweepForUser(userId);
  await runIntelligenceSweepForUser(userId); // Repeat sweep must deduplicate, NOT duplicate alerts!
  const notifsRes = await api('/api/intelligence/notifications', { cookie });
  assert.equal(notifsRes.status, 200);
  const authAlerts = notifsRes.json.notifications.filter((n) => n.category === 'auth_expired');
  assert.equal(authAlerts.length, 1, 'Repeated sweep must deduplicate identical alert');

  const interactRes = await api(`/api/intelligence/notifications/${authAlerts[0].id}/interact`, {
    method: 'POST',
    cookie,
    body: { action: 'dismiss' },
  });
  assert.equal(interactRes.status, 200);
  const afterDismiss = await api('/api/intelligence/notifications', { cookie });
  assert.equal(afterDismiss.json.notifications.filter((n) => n.id === authAlerts[0].id).length, 0);

  // 6. Daily Briefing (real counts + no daily duplicates)
  const brief1 = await api('/api/intelligence/briefing', { cookie });
  assert.equal(brief1.status, 200);
  assert.equal(brief1.json.enabled, true);
  assert.ok(brief1.json.stats.photosAdded24h >= 2);
  assert.ok(brief1.json.stats.videosAdded24h >= 1);
  assert.equal(brief1.json.stats.pendingBackups, 1);

  const brief2 = await api('/api/intelligence/briefing', { cookie });
  assert.equal(brief2.json.id, brief1.json.id);
  const briefDocs = await (await col('daily_briefings')).countDocuments({ user_id: userId });
  assert.equal(briefDocs, 1, 'Daily briefing must be cached once per user+dateKey');

  // 7. Temporal + Client E2EE Trips + Merge + Split + Zero-Knowledge assertion
  const tripsList = await api('/api/intelligence/trips', { cookie });
  assert.equal(tripsList.status, 200);
  assert.ok(tripsList.json.trips.length >= 1, 'Should auto-cluster 7-item multi-day trip');

  const encTripMeta1 = sealMeta({ name: 'Trip to Tirupati', parentPath: '/trips', mimeCategory: 'trip', locationLabel: 'Tirupati' }, 'trip:client_tirupati_1');
  const encTripMeta2 = sealMeta({ name: 'Ooty Hills', parentPath: '/trips', mimeCategory: 'trip', locationLabel: 'Ooty' }, 'trip:client_ooty_2');
  const syncTripsRes = await api('/api/intelligence/trips/sync', {
    method: 'POST',
    cookie,
    body: {
      trips: [
        {
          id: 'client_tirupati_1',
          startDate: '2025-11-10T09:00:00Z',
          endDate: '2025-11-12T18:00:00Z',
          photoCount: 4,
          videoCount: 0,
          entryIds: tripEntryIds.slice(0, 4),
          encryptedTripMeta: encTripMeta1,
          confidence: 0.91,
          hasLocation: true,
        },
        {
          id: 'client_ooty_2',
          startDate: '2025-12-01T09:00:00Z',
          endDate: '2025-12-02T18:00:00Z',
          photoCount: 2,
          videoCount: 1,
          entryIds: tripEntryIds.slice(4, 7),
          encryptedTripMeta: encTripMeta2,
          confidence: 0.88,
          hasLocation: false,
        },
      ],
    },
  });
  assert.equal(syncTripsRes.status, 200);

  // Verify DB never stores plaintext trip title/destination
  const rawTripDoc = await (await col('detected_trips')).findOne({ id: 'client_tirupati_1', user_id: userId });
  assert.equal(JSON.stringify(rawTripDoc).includes('Tirupati'), false, 'Plaintext destination MUST NOT exist in DB');
  assert.equal(rawTripDoc.encrypted_trip_meta, encTripMeta1);

  // Merge + Split test
  const merged = await api('/api/intelligence/trips/merge', {
    method: 'POST',
    cookie,
    body: { tripIds: ['client_tirupati_1', 'client_ooty_2'], encryptedTripMeta: encTripMeta1 },
  });
  assert.equal(merged.status, 200);
  assert.equal(merged.json.trip.entryIds.length, 7);

  const splitRes = await api('/api/intelligence/trips/client_tirupati_1/split', {
    method: 'POST',
    cookie,
    body: { splitAtEntryId: 'trip_entry_5' },
  });
  assert.equal(splitRes.status, 200);
  assert.equal(splitRes.json.updatedTrip.entryIds.length, 4);
  assert.equal(splitRes.json.createdTrip.entryIds.length, 3);

  // 8. Natural-language Metadata Search Facets (unbacked, size_desc, on this day, screenshot, pagination)
  const unbackedSearch = await api('/api/intelligence/search?backupState=unbacked_only&kind=photo', { cookie });
  assert.equal(unbackedSearch.status, 200);
  assert.ok(unbackedSearch.json.items.some((i) => i.entryId === 'unbacked_photo_1'));
  assert.ok(!unbackedSearch.json.items.some((i) => i.entryId === 'shot_1'));

  const largestVideo = await api('/api/intelligence/search?kind=video&sortBy=size_desc&limit=5', { cookie });
  assert.equal(largestVideo.status, 200);
  assert.equal(largestVideo.json.items[0].entryId, 'large_video_1');

  const otdSearch = await api(`/api/intelligence/search?monthDay=${mmDd}&year=${now.getUTCFullYear() - 1}`, { cookie });
  assert.equal(otdSearch.status, 200);
  assert.ok(otdSearch.json.items.some((i) => i.entryId === 'on_this_day_last_year'));

  const shotSearch = await api('/api/intelligence/search?isScreenshot=true', { cookie });
  assert.equal(shotSearch.status, 200);
  assert.ok(shotSearch.json.items.some((i) => i.entryId === 'shot_1'));

  // 9. Preferences (require repeat interactions, bounded scores, reset)
  await api('/api/intelligence/activity/track', {
    method: 'POST',
    cookie,
    body: { category: 'search', action: 'nl_search', prefGroup: 'category', prefKey: 'beaches', prefDelta: 0.3 },
  });
  await api('/api/intelligence/activity/track', {
    method: 'POST',
    cookie,
    body: { category: 'search', action: 'nl_search', prefGroup: 'category', prefKey: 'beaches', prefDelta: 0.3 },
  });
  const prefRes = await api('/api/intelligence/preferences', { cookie });
  assert.equal(prefRes.status, 200);
  assert.ok(prefRes.json.categoryWeights.beaches.score > 0 && prefRes.json.categoryWeights.beaches.score <= 1.0);

  const resetPref = await api('/api/intelligence/preferences/reset', { method: 'POST', cookie });
  assert.equal(resetPref.status, 200);
  assert.deepEqual(resetPref.json.preferences.categoryWeights, {});

  // 10. Settings Disable & Core Storage Isolation + Total Data Wipe
  const disabledSet = await api('/api/intelligence/settings', {
    method: 'PATCH',
    cookie,
    body: { enabled: false, locationGroupingEnabled: false },
  });
  assert.equal(disabledSet.status, 200);
  assert.equal(disabledSet.json.enabled, false);

  const dashDisabled = await api('/api/intelligence/dashboard', { cookie });
  assert.equal(dashDisabled.status, 200);
  assert.equal(dashDisabled.json.enabled, false);

  // Core Photos API MUST remain fully operational when Intelligence is disabled
  const photosTimeline = await api('/api/photos/timeline?limit=50&kind=all', { cookie });
  assert.equal(photosTimeline.status, 200);
  assert.ok(photosTimeline.json.items.length >= 10, 'Core Cloudora media catalog unaffected when intelligence disabled');

  const wipe = await api('/api/intelligence/data', { method: 'DELETE', cookie });
  assert.equal(wipe.status, 200);
  assert.equal(await (await col('detected_trips')).countDocuments({ user_id: userId }), 0);
  assert.equal(await (await col('activity_events')).countDocuments({ user_id: userId }), 0);
  assert.equal(await (await col('daily_briefings')).countDocuments({ user_id: userId }), 0);
  assert.equal(await (await col('intelligence_notifications')).countDocuments({ user_id: userId }), 0);

  // Core files MUST still exist after wiping Intelligence data
  const afterWipePhotos = await api('/api/photos/timeline?limit=50&kind=all', { cookie });
  assert.equal(afterWipePhotos.status, 200);
  assert.ok(afterWipePhotos.json.items.length >= 10);

  console.log('✅ Personal Intelligence End-to-End Test Suite PASSED!');
} catch (err) {
  console.error('❌ intelligence_end_to_end.test.js failed:', err);
  process.exitCode = 1;
} finally {
  server.closeAllConnections?.();
  await new Promise((resolve) => server.close(resolve));
  process.exit(process.exitCode || 0);
}
