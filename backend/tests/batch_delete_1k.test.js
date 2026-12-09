import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import sodium from 'libsodium-wrappers-sumo';

process.env.USE_INMEMORY_DB = 'true';
process.env.NODE_ENV = 'test';
process.env.SESSION_SECRET = 'test-batch-delete-1k-secret';

await sodium.ready;

const { createAppServer } = await import('../src/index.js');
const { col } = await import('../src/db/mongo.js');
const { sealSecret } = await import('../src/utils/secretSeal.js');
const { waitForPendingDeletePurges } = await import('../src/routes/files.js');

const deletedDriveIds = [];
const origFetch = globalThis.fetch;
globalThis.fetch = async (url, init = {}) => {
  const urlStr = String(url);
  if (urlStr.includes('oauth2.googleapis.com/token')) {
    return new Response(JSON.stringify({ access_token: 'mock_del_oauth_token', expires_in: 3600 }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    });
  }
  if (urlStr.includes('https://www.googleapis.com/drive/v3/files/') && init?.method === 'DELETE') {
    const fid = decodeURIComponent(urlStr.split('/files/')[1].split('?')[0]);
    deletedDriveIds.push(fid);
    return new Response(null, { status: 204 });
  }
  return origFetch(url, init);
};

const { server } = await createAppServer();
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const port = server.address().port;
const baseUrl = `http://127.0.0.1:${port}`;

try {
  // 1. Register user + pair agent
  const regRes = await origFetch(`${baseUrl}/api/auth/register`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      email: 'batchdel@cloudora.test',
      password: 'StrongPassword!42',
      displayName: 'Batch Delete Tester',
    }),
  });
  assert.equal(regRes.status, 201);
  const cookie = regRes.headers.get('set-cookie').split(';')[0];
  const meJson = await (await origFetch(`${baseUrl}/api/auth/me`, { headers: { Cookie: cookie } })).json();
  const userId = meJson.user.id;

  const pairRes = await origFetch(`${baseUrl}/api/devices/pair`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ deviceName: 'Agent 1K' }),
  });
  const { code } = await pairRes.json();
  const compJson = await (
    await origFetch(`${baseUrl}/api/devices/complete-pairing`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ code, deviceName: 'Agent 1K' }),
    })
  ).json();
  const { deviceId } = compJson;

  // Seed mock Drive account with sealed tokens so deleteDriveFile exercises real fetch() concurrency
  const drivesCol = await col('google_drive_accounts');
  await drivesCol.insertOne({
    id: 'drv_acc_del_test',
    user_id: userId,
    email: 'deltest@gmail.com',
    enabled: true,
    status: 'connected',
    encrypted_refresh_token: sealSecret('mock_refresh_tok'),
    sealed_client_id: sealSecret('mock_client_id'),
    sealed_client_secret: sealSecret('mock_client_secret'),
    priority: 1,
    total_bytes: 15 * 1024 * 1024 * 1024,
    used_bytes: 0,
  });

  // 2. Seed 1,000 files + 5 shared thumb packs + 1 keep-alive file referencing pack_keep
  const cacheCol = await col('file_metadata_cache');
  const docs = [];
  const itemsPayload = [];
  const SHARED_DELETE_PACK = 'pack_delete_all_0';
  const SHARED_KEEP_PACK = 'pack_keep_alive_1';

  for (let i = 0; i < 1000; i++) {
    const eid = `entry_1k_${i}`;
    const packId = i === 0 ? SHARED_KEEP_PACK : `${SHARED_DELETE_PACK}_${Math.floor(i / 200)}`;
    docs.push({
      id: `${deviceId}:internal:${eid}`,
      user_id: userId,
      device_id: deviceId,
      volume_key: 'internal',
      entry_id: eid,
      parent_id: 'root',
      is_dir: false,
      relative_path: `.cloudora-vault/${eid}.clde2`,
      encryption_version: 'e2ee-v3',
      wrapped_fek: `w_${i}`,
      encrypted_meta: `m_${i}`,
      drive_account_id: 'drv_acc_del_test',
      drive_file_id: `drv_file_${i}`,
      drive_thumb_account_id: 'drv_acc_del_test',
      thumb_pack_drive_id: packId,
      thumb_offset: i * 10,
      thumb_length: 10,
      video_cache_file_id: i % 10 === 0 ? `drv_vc_${i}` : undefined,
      video_cache_account_id: i % 10 === 0 ? 'drv_acc_del_test' : undefined,
      size: 1024,
      plain_size: 1000,
      modified_at: new Date(),
      cached_at: new Date(),
    });
    itemsPayload.push({ entryId: eid });
  }
  // Keep 1 survivor referencing SHARED_KEEP_PACK so SHARED_KEEP_PACK is NOT deleted from Drive!
  docs.push({
    id: `${deviceId}:internal:survivor_1`,
    user_id: userId,
    device_id: deviceId,
    volume_key: 'internal',
    entry_id: 'survivor_1',
    parent_id: 'root',
    is_dir: false,
    relative_path: '.cloudora-vault/survivor_1.clde2',
    encryption_version: 'e2ee-v3',
    wrapped_fek: 'w_surv',
    encrypted_meta: 'm_surv',
    drive_thumb_account_id: 'drv_acc_del_test',
    thumb_pack_drive_id: SHARED_KEEP_PACK,
    size: 512,
    modified_at: new Date(),
    cached_at: new Date(),
  });
  for (const doc of docs) {
    await cacheCol.insertOne(doc);
  }

  // 3. Call POST /api/files/delete-batch for all 1,000 items at once
  const tStart = Date.now();
  const delRes = await origFetch(`${baseUrl}/api/files/delete-batch`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({
      deviceId,
      volumeKey: 'internal',
      items: itemsPayload,
    }),
  });
  const elapsedMs = Date.now() - tStart;
  assert.equal(delRes.status, 200);
  const delJson = await delRes.json();
  assert.equal(delJson.ok, true);
  assert.equal(delJson.deletedCount, 1000);
  assert.equal(delJson.purgeQueued, true);
  console.log(`1,000-file batch delete HTTP response completed in ${elapsedMs}ms`);

  // Verify MongoDB cache & pending_agent_deletes were updated immediately
  const remainingCount = await cacheCol.countDocuments({ user_id: userId });
  assert.equal(remainingCount, 1); // Only survivor_1 remains!

  const pendingCol = await col('pending_agent_deletes');
  const pendingCount = await pendingCol.countDocuments({ device_id: deviceId });
  assert.equal(pendingCount, 1000);

  // Wait for background Drive/Cloud purge and verify all 1000 files + 100 video caches + 5 orphaned packs deleted, while SHARED_KEEP_PACK survived
  await waitForPendingDeletePurges();

  assert.equal(deletedDriveIds.includes('drv_file_0'), true);
  assert.equal(deletedDriveIds.includes('drv_file_999'), true);
  assert.equal(deletedDriveIds.includes('drv_vc_0'), true);
  assert.equal(deletedDriveIds.includes(`${SHARED_DELETE_PACK}_1`), true);
  assert.equal(deletedDriveIds.includes(SHARED_KEEP_PACK), false, 'Pack still referenced by survivor_1 must NOT be deleted');

  console.log(`ALL 1K BATCH DELETE TESTS PASSED (${deletedDriveIds.length} Drive objects purged cleanly)`);
} catch (err) {
  console.error('TEST FAILED:', err);
  process.exitCode = 1;
} finally {
  globalThis.fetch = origFetch;
  server.closeAllConnections?.();
  await new Promise((resolve) => server.close(resolve));
  process.exit(process.exitCode || 0);
}
