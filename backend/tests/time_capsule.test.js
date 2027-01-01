import test from 'node:test';
import assert from 'node:assert/strict';
import { config } from '../src/config.js';

config.useInMemoryDb = true;

const { col, initSchema } = await import('../src/db/mongo.js');
const {
  createOrUpdateCapsule,
  sealCapsule,
  inviteCapsuleMember,
  revokeCapsuleMember,
  openCapsule,
  listCapsulesForUser,
} = await import('../src/modules/capsule/capsuleService.js');
const {
  scoreMemoryCluster,
  clusterMediaByTimeAndLocation,
  runAutomaticCapsuleDiscovery,
  correctCapsule,
  mergeCapsules,
} = await import('../src/modules/capsule/capsuleIntelligenceService.js');
const { runCapsuleReleaseSweep } = await import('../src/modules/capsule/capsuleReleaseScheduler.js');
const { getCapsulePreferences, updateCapsulePreferences } = await import('../src/modules/capsule/capsulePreferencesService.js');

await initSchema();

test('Automatic capsule discovery generates monthly/yearly/event capsules without duplicates', async () => {
  const userId = 'u_auto_1';
  const cacheCol = await col('file_metadata_cache');
  const baseDate = new Date('2026-06-15T10:00:00Z').getTime();
  for (let i = 0; i < 14; i++) {
    await cacheCol.insertOne({
      id: `dev1:internal:f_${i}`,
      user_id: userId,
      device_id: 'dev1',
      volume_key: 'internal',
      entry_id: `f_${i}`,
      is_dir: false,
      is_deleted: false,
      is_screenshot: false,
      is_favorite: i < 4,
      media_kind: 'photo',
      taken_at: new Date(baseDate + i * 10 * 60 * 1000).toISOString(),
      uploaded_at: new Date().toISOString(),
    });
  }

  const r1 = await runAutomaticCapsuleDiscovery(userId);
  assert.equal(r1.ok, true);
  assert.ok(r1.createdCount >= 2, 'Expected event/monthly/yearly capsules to be created');

  // Re-run discovery: must be idempotent and create 0 duplicates
  const r2 = await runAutomaticCapsuleDiscovery(userId);
  assert.equal(r2.createdCount, 0);

  const list = await listCapsulesForUser(userId);
  assert.ok(list.some((c) => c.capsule_type === 'MONTHLY'));
  assert.ok(list.some((c) => c.capsule_type === 'YEARLY'));
});

test('Relevance scoring filters out low-signal single screenshots', () => {
  const low = [{ is_screenshot: true, is_favorite: false, media_kind: 'photo' }];
  const high = Array.from({ length: 6 }, (_, i) => ({
    is_screenshot: false,
    is_favorite: i < 2,
    media_kind: 'photo',
    gps_lat: 17.385,
    gps_lon: 78.486,
  }));
  assert.ok(scoreMemoryCluster(high) > scoreMemoryCluster(low));
  const clusters = clusterMediaByTimeAndLocation([
    { id: 's1', is_screenshot: true, taken_at: '2026-01-01T10:00:00Z' },
    { id: 'p1', is_screenshot: false, taken_at: '2026-01-01T10:00:00Z' },
  ]);
  assert.equal(clusters.length, 1);
  assert.equal(clusters[0].length, 1);
});

test('Capsule lifecycle, unauthorized access, revocation, and release scheduler', async () => {
  const owner = 'u_owner';
  const guest = 'u_guest';
  const cap = await createOrUpdateCapsule(owner, {
    title: '2030 Future Capsule',
    capsuleType: 'FUTURE_SELF',
    encryptedPayload: 'cipher_blob_base64',
    ownerWrappedKey: 'owner_wrapped_ck',
  });
  assert.equal(cap.state, 'DRAFT');

  const futureMs = Date.now() + 60_000;
  const sealed = await sealCapsule(owner, cap.id, {
    unlockConditions: [{ conditionType: 'DATE', unlockAtMs: futureMs }],
  });
  assert.equal(sealed.state, 'SEALED');

  // Cannot open before unlock time
  await assert.rejects(() => openCapsule(owner, cap.id, {}), /Unlock conditions/);

  // Invite & revoke guest
  await inviteCapsuleMember(owner, cap.id, {
    recipientUserId: guest,
    recipientDeviceId: 'dev_g',
    wrappedCapsuleKey: 'guest_wrapped_ck',
  });
  await revokeCapsuleMember(owner, cap.id, guest, 'revoked_test');
  await assert.rejects(() => openCapsule(guest, cap.id, {}), /Unauthorized/);

  // Simulate due release job -> scheduler transitions SEALED -> ELIGIBLE
  const jobsCol = await col('capsule_release_jobs');
  await jobsCol.updateOne({ capsule_id: cap.id }, { $set: { unlock_at_ms: Date.now() - 1000 } });
  const sweep = await runCapsuleReleaseSweep();
  assert.equal(sweep.released, 1);

  const opened = await openCapsule(owner, cap.id, {});
  assert.equal(opened.capsule.state, 'OPENED');
  assert.equal(opened.keyEnvelope, 'owner_wrapped_ck');
});

test('Correction, merge, and privacy-first default preferences', async () => {
  const u = 'u_prefs';
  const prefs = await getCapsulePreferences(u);
  assert.equal(prefs.peopleOptInEnabled, false);
  assert.equal(prefs.cloudAiConsent, false);
  const updated = await updateCapsulePreferences(u, { setupCompleted: true, futureDefaultYears: 5 });
  assert.equal(updated.setupCompleted, true);
  assert.equal(updated.futureDefaultYears, 5);

  const c1 = await createOrUpdateCapsule(u, { title: 'A', encryptedPayload: 'x', ownerWrappedKey: 'k1' });
  const c2 = await createOrUpdateCapsule(u, { title: 'B', encryptedPayload: 'y', ownerWrappedKey: 'k2' });
  const corrected = await correctCapsule(u, c1.id, { title: 'Renamed A', addMediaIds: ['m1', 'm2'] });
  assert.equal(corrected.title, 'Renamed A');
  const merged = await mergeCapsules(u, c2.id, c1.id);
  assert.equal(merged.id, c1.id);
});
