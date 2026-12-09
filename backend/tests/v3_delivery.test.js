import assert from 'node:assert/strict';

process.env.USE_INMEMORY_DB = 'true';
process.env.NODE_ENV = 'test';
process.env.SESSION_SECRET = 'test-session-secret-only-for-automated-tests';
process.env.TIGRIS_ENDPOINT = 'https://fly.storage.tigris.dev';
process.env.TIGRIS_REGION = 'auto';
process.env.TIGRIS_BUCKET = 'cloudora-staging-test';
process.env.TIGRIS_ACCESS_KEY_ID = 'tid_test_key';
process.env.TIGRIS_SECRET_ACCESS_KEY = 'tsec_test_secret';
process.env.TIGRIS_FREE_STORAGE_BUDGET_BYTES = String(5 * 1024 * 1024); // 5 MiB test budget
process.env.B2_ENDPOINT = 'https://s3.us-west-004.backblazeb2.com';
process.env.B2_REGION = 'us-west-004';
process.env.B2_BUCKET = 'cloudora-test-bucket';
process.env.B2_KEY_ID = '0050fd9841a9e450000000001';
process.env.B2_APPLICATION_KEY = 'K005testapplicationkeysecret123456';
process.env.ENABLE_B2_OFFLINE_SHARING_FALLBACK = 'false';

// Intercept outbound S3 DELETE calls in test mode so cleanup tests don't hit external network
const origFetch = globalThis.fetch;
globalThis.fetch = async (url, opts) => {
  const s = String(url);
  if (
    (s.includes('fly.storage.tigris.dev') || s.includes('backblazeb2.com') || s.includes('filebase.io') || s.includes('dbbyte.com')) &&
    opts?.method === 'DELETE'
  ) {
    return new Response(null, { status: 204 });
  }
  return origFetch(url, opts);
};

const { createAppServer } = await import('../src/index.js');
const { config } = await import('../src/config.js');
const { col } = await import('../src/db/mongo.js');
const { runDeliveryCleanup } = await import('../src/services/deliveryCleanup.js');
const { MSG } = await import('../src/ws/protocol.js');
const { default: WebSocket } = await import('ws');

// Isolate Tests 1-8 from local .env DBByte/Filebase credentials
config.dbbyte.bucket = '';
config.filebase.bucket = '';

async function runTests() {
  const { server, shutdown } = await createAppServer();
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const port = server.address().port;
  const baseUrl = `http://127.0.0.1:${port}`;

  try {
    // 1. Register user + pair offline Agent device
    const reg = await fetch(`${baseUrl}/api/auth/register`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ email: 'v3@cloudora.test', password: 'StrongPassword123!' }),
    });
    assert.equal(reg.status, 201);
    const cookie = reg.headers.get('set-cookie').split(';')[0];

    const pairRes = await fetch(`${baseUrl}/api/devices/auto-pair`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ deviceName: 'Redmi V3 Storage' }),
    });
    assert.equal(pairRes.status, 201);
    const paired = await pairRes.json();

    const filebaseCachedRes = await fetch(`${baseUrl}/api/delivery/filebase/cached`, {
      headers: { Cookie: cookie },
    });
    assert.equal(filebaseCachedRes.status, 200);
    const filebaseCached = await filebaseCachedRes.json();
    assert.equal(filebaseCached.available, false);
    assert.deepEqual(filebaseCached.items, []);

    // 2. Normal offline delivery selects Tigris (NOT B2)
    const createRes = await fetch(`${baseUrl}/api/delivery/jobs`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        destDeviceId: paired.deviceId,
        volumeKey: 'internal',
        fileId: 'file_tigris_001',
        idempotencyKey: 'idem_001',
        wrappedFek: 'wfek_1',
        encryptedMeta: 'emeta_1',
        plainSize: 3 * 1024 * 1024,
        encryptedSize: 3 * 1024 * 1024,
        plainSha256: 'abc123',
        mimeCategory: 'video',
      }),
    });
    assert.equal(createRes.status, 201);
    const created = await createRes.json();
    assert.equal(created.provider, 'tigris');
    assert.ok(created.job.object_key.startsWith('staging/'));
    assert.ok(created.uploadUrl.includes('fly.storage.tigris.dev'));

    // 3. Idempotent retry returns same job without duplicate
    const dupRes = await fetch(`${baseUrl}/api/delivery/jobs`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        destDeviceId: paired.deviceId,
        volumeKey: 'internal',
        fileId: 'file_tigris_001',
        idempotencyKey: 'idem_001',
        wrappedFek: 'wfek_1',
        encryptedMeta: 'emeta_1',
        encryptedSize: 3 * 1024 * 1024,
      }),
    });
    assert.equal(dupRes.status, 200);
    const dupJson = await dupRes.json();
    assert.equal(dupJson.deduplicated, true);
    assert.equal(dupJson.job.id, created.job.id);

    // 4. Mark staged while Agent is offline -> WAITING_FOR_AGENT
    const stagedRes = await fetch(`${baseUrl}/api/delivery/jobs/${created.job.id}/staged`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: '{}',
    });
    assert.equal(stagedRes.status, 200);
    const stagedJson = await stagedRes.json();
    assert.equal(stagedJson.status, 'WAITING_FOR_AGENT');

    // 5. Tigris budget exhaustion (3 MiB used + 3 MiB new > 5 MiB) does NOT trigger B2 when fallback disabled
    const overRes = await fetch(`${baseUrl}/api/delivery/jobs`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        destDeviceId: paired.deviceId,
        volumeKey: 'internal',
        fileId: 'file_over_002',
        idempotencyKey: 'idem_002',
        wrappedFek: 'wfek_2',
        encryptedMeta: 'emeta_2',
        encryptedSize: 3 * 1024 * 1024,
        allowEmergencyFallback: true,
      }),
    });
    assert.equal(overRes.status, 202);
    const overJson = await overRes.json();
    assert.equal(overJson.waiting, true);
    assert.equal(overJson.job.status, 'WAITING_FOR_STORAGE');

    // 6. When ENABLE_B2_OFFLINE_SHARING_FALLBACK=true, emergency fallback uses emergency-staging/ prefix
    config.staging.enableB2OfflineSharingFallback = true;
    const fbRes = await fetch(`${baseUrl}/api/delivery/jobs`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        destDeviceId: paired.deviceId,
        volumeKey: 'internal',
        fileId: 'file_fb_003',
        idempotencyKey: 'idem_003',
        wrappedFek: 'wfek_3',
        encryptedMeta: 'emeta_3',
        encryptedSize: 3 * 1024 * 1024,
        allowEmergencyFallback: true,
      }),
    });
    assert.equal(fbRes.status, 201);
    const fbJson = await fbRes.json();
    assert.equal(fbJson.provider, 'b2_emergency');
    assert.ok(fbJson.job.object_key.startsWith('emergency-staging/'));
    config.staging.enableB2OfflineSharingFallback = false;

    // A retry must not reuse a staging URL after the provider leaves its emergency role.
    await fetch(`${baseUrl}/api/cloud/providers/tigris`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ enabled: false }),
    });
    await fetch(`${baseUrl}/api/cloud/providers/b2_emergency`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ enabled: false, mode: 'disabled' }),
    });
    const blockedRetryRes = await fetch(`${baseUrl}/api/delivery/jobs`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        destDeviceId: paired.deviceId,
        volumeKey: 'internal',
        fileId: 'file_fb_003',
        idempotencyKey: 'idem_003',
        wrappedFek: 'wfek_3',
        encryptedMeta: 'emeta_3',
        encryptedSize: 3 * 1024 * 1024,
        allowEmergencyFallback: true,
      }),
    });
    assert.equal(blockedRetryRes.status, 202);
    const blockedRetry = await blockedRetryRes.json();
    assert.equal(blockedRetry.waiting, true);
    assert.equal(blockedRetry.job.provider, null);
    await fetch(`${baseUrl}/api/cloud/providers/tigris`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ enabled: true, mode: 'staging' }),
    });
    await fetch(`${baseUrl}/api/cloud/providers/b2_emergency`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ enabled: true, mode: 'emergency' }),
    });

    // 7. Reconnect Agent -> receives DELIVERY_AVAILABLE -> checksum mismatch rejected -> valid ACK cleans & frees capacity
    const ws = new WebSocket(`ws://127.0.0.1:${port}/ws/agent`);
    await new Promise((resolve, reject) => { ws.once('open', resolve); ws.once('error', reject); });
    const deliveryNotifP = new Promise((resolve) => {
      ws.on('message', function onM(raw, isBin) {
        if (isBin) return;
        const m = JSON.parse(raw.toString('utf8'));
        if (m.type === MSG.DELIVERY_AVAILABLE && m.jobId === created.job.id) {
          ws.off('message', onM);
          resolve(m);
        }
      });
    });
    ws.send(JSON.stringify({
      protocolVersion: '1.0',
      type: MSG.DEVICE_REGISTER,
      requestId: 'r_v3',
      deviceId: paired.deviceId,
      deviceToken: paired.deviceToken,
      deviceName: 'Redmi V3 Storage',
      agentVersion: '1.0.0',
      volumes: [],
    }));
    const notif = await deliveryNotifP;
    assert.equal(notif.provider, 'tigris');

    // Checksum mismatch rejected with 422
    const badAck = await fetch(`${baseUrl}/api/delivery/jobs/${created.job.id}/ack`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ verifiedSha256: 'wrong_sha' }),
    });
    assert.equal(badAck.status, 422);

    // Valid ACK marks DELIVERED & cleans staging object, freeing Tigris 5 MiB pool
    const goodAck = await fetch(`${baseUrl}/api/delivery/jobs/${created.job.id}/ack`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ verifiedSha256: 'abc123', localPath: 'cloudora/Videos/clip.mp4' }),
    });
    assert.equal(goodAck.status, 200);
    const ackJson = await goodAck.json();
    assert.equal(ackJson.status, 'DELIVERED');
    assert.equal(ackJson.stagingCleaned, true);

    // Capacity is now reusable on Tigris for a new 3 MiB upload!
    const reuseRes = await fetch(`${baseUrl}/api/delivery/jobs`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        destDeviceId: paired.deviceId,
        volumeKey: 'internal',
        fileId: 'file_reuse_004',
        idempotencyKey: 'idem_004',
        wrappedFek: 'wfek_4',
        encryptedMeta: 'emeta_4',
        encryptedSize: 3 * 1024 * 1024,
      }),
    });
    assert.equal(reuseRes.status, 201);
    const reuseJson = await reuseRes.json();
    assert.equal(reuseJson.provider, 'tigris');

    // 8. Expired job cleanup removes expired staging without touching active jobs
    const jobsCol = await col('delivery_jobs');
    await jobsCol.updateOne(
      { id: blockedRetry.job.id },
      { $set: { status: 'WAITING_FOR_AGENT', expires_at: new Date(Date.now() - 1000) } }
    );
    const cleanRes = await runDeliveryCleanup();
    assert.equal(cleanRes.cleanedExpired, 1);
    assert.equal((await jobsCol.findOne({ id: reuseJson.job.id })).status, 'UPLOADING_TO_STAGING');

    // 9. DBByte overflow & Filebase long-term LRU eviction
    config.dbbyte.endpoint = 'https://s3.dbbyte.com';
    config.dbbyte.bucket = 'test-dbbyte';
    config.dbbyte.accessKeyId = 'dbs_test';
    config.dbbyte.secretAccessKey = 'dbk_test';
    config.dbbyte.freeStorageBudgetBytes = 5 * 1024 * 1024;
    config.tigris.freeStorageBudgetBytes = 1024; // force Tigris overflow
    const dbRes = await fetch(`${baseUrl}/api/delivery/jobs`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        destDeviceId: paired.deviceId,
        volumeKey: 'internal',
        fileId: 'file_db_009',
        idempotencyKey: 'idem_009',
        wrappedFek: 'wfek_9',
        encryptedMeta: 'emeta_9',
        encryptedSize: 1024 * 1024,
      }),
    });
    assert.equal(dbRes.status, 201);
    const dbJson = await dbRes.json();
    assert.equal(dbJson.provider, 'dbbyte');

    // Filebase LRU eviction test
    config.filebase.endpoint = 'https://s3.filebase.io';
    config.filebase.bucket = 'test-filebase';
    config.filebase.accessKeyId = 'fb_test';
    config.filebase.secretAccessKey = 'fb_secret';
    config.filebase.maxQuotaBytes = 2 * 1024 * 1024;
    const cacheCol = await col('file_metadata_cache');
    const testUser = await (await col('users')).findOne({ email: 'v3@cloudora.test' });
    await cacheCol.insertOne({
      id: `${paired.deviceId}:internal:lru_old`,
      user_id: testUser.id,
      device_id: paired.deviceId,
      volume_key: 'internal',
      entry_id: 'lru_old',
      filebase_object_key: 'cache/u/d/lru_old.clde2',
      filebase_size: 1500 * 1024,
      filebase_last_accessed_at: new Date(Date.now() - 60_000),
    });
    await cacheCol.insertOne({
      id: `${paired.deviceId}:internal:lru_new`,
      user_id: testUser.id,
      device_id: paired.deviceId,
      volume_key: 'internal',
      entry_id: 'lru_new',
      filebase_object_key: 'cache/u/d/lru_new.clde2',
      filebase_size: 1000 * 1024,
      filebase_last_accessed_at: new Date(),
    });
    const fbInitRes = await fetch(`${baseUrl}/api/delivery/filebase/cache-init`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId: paired.deviceId,
        volumeKey: 'internal',
        fileId: 'lru_incoming',
        encryptedSize: 900 * 1024,
      }),
    });
    assert.equal(fbInitRes.status, 201);
    const oldDoc = await cacheCol.findOne({ id: `${paired.deviceId}:internal:lru_old` });
    const newDoc = await cacheCol.findOne({ id: `${paired.deviceId}:internal:lru_new` });
    assert.equal(oldDoc.filebase_object_key, undefined);
    assert.equal(newDoc.filebase_object_key, 'cache/u/d/lru_new.clde2');

    ws.terminate();
    console.log('✅ All 9 Cloudora V3 Tigris, DBByte Overflow, Filebase LRU & Delivery Engine Tests PASSED!');
  } finally {
    await shutdown();
  }
}

runTests().catch((err) => {
  console.error('❌ V3 delivery test failed:', err);
  process.exit(1);
});
