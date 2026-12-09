import assert from 'node:assert/strict';

process.env.USE_INMEMORY_DB = 'true';
process.env.NODE_ENV = 'test';
process.env.SESSION_SECRET = 'test-session-secret-only-for-automated-tests';
process.env.B2_ENDPOINT = 'https://s3.us-west-004.backblazeb2.com';
process.env.B2_REGION = 'us-west-004';
process.env.B2_BUCKET = 'cloudora-test-bucket';
process.env.B2_KEY_ID = '0050fd9841a9e450000000001';
process.env.B2_APPLICATION_KEY = 'K005testapplicationkeysecret123456';
process.env.B2_MAX_QUOTA_BYTES = String(5 * 1024 * 1024); // 5 MiB cap for test

const originalFetch = globalThis.fetch;
const deletedB2Urls = [];
let failNextB2Delete = false;
globalThis.fetch = async (url, options) => {
  const requestUrl = String(url);
  if (requestUrl.includes('backblazeb2.com') && options?.method === 'DELETE') {
    deletedB2Urls.push(requestUrl);
    if (failNextB2Delete) {
      failNextB2Delete = false;
      return new Response(null, { status: 500 });
    }
    return new Response(null, { status: 204 });
  }
  return originalFetch(url, options);
};

const { createAppServer } = await import('../src/index.js');
const { col } = await import('../src/db/mongo.js');
const { isB2Configured, presignB2Url } = await import('../src/services/b2Storage.js');
const { MSG } = await import('../src/ws/protocol.js');
const { default: WebSocket } = await import('ws');

async function runTests() {
  assert.equal(isB2Configured(), true);

  // 1. Verify SigV4 Presigned PUT & GET URLs
  const putUrl = presignB2Url({ method: 'PUT', objectKey: 'u1/d1/f1.clde2', expiresSec: 600 });
  const parsedPut = new URL(putUrl);
  assert.equal(parsedPut.origin, 'https://s3.us-west-004.backblazeb2.com');
  assert.equal(parsedPut.pathname, '/cloudora-test-bucket/u1/d1/f1.clde2');
  assert.equal(parsedPut.searchParams.get('X-Amz-Algorithm'), 'AWS4-HMAC-SHA256');
  assert.ok(parsedPut.searchParams.get('X-Amz-Signature')?.length === 64);

  const { server, shutdown } = await createAppServer();
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const port = server.address().port;
  const baseUrl = `http://127.0.0.1:${port}`;

  try {
    // 2. Register user + unified auto-pair (no pairing code needed)
    const regRes = await fetch(`${baseUrl}/api/auth/register`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        email: 'unified@cloudora.local',
        password: 'SuperSecurePassword123!',
        displayName: 'UnifiedUser',
      }),
    });
    assert.equal(regRes.status, 201);
    const cookie = regRes.headers.get('set-cookie').split(';')[0];
    const userId = (await regRes.json()).user.id;

    const autoPairRes = await fetch(`${baseUrl}/api/devices/auto-pair`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ deviceName: 'Redmi Unified' }),
    });
    assert.equal(autoPairRes.status, 201);
    const paired = await autoPairRes.json();
    assert.ok(paired.deviceId.startsWith('redmi-'));
    assert.ok(paired.deviceToken.length >= 32);

    const b2LruRole = await fetch(`${baseUrl}/api/cloud/providers/b2_emergency`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ enabled: true, mode: 'lru_cache' }),
    });
    assert.equal(b2LruRole.status, 200);

    const cacheCol = await col('file_metadata_cache');
    const b2ObjectKey = `${userId}/${paired.deviceId}/b2_purge_legacy.clde2`;
    await cacheCol.updateOne(
      { id: `${paired.deviceId}:internal:b2_purge_legacy` },
      {
        $set: {
          id: `${paired.deviceId}:internal:b2_purge_legacy`,
          user_id: userId,
          device_id: paired.deviceId,
          volume_key: 'internal',
          entry_id: 'b2_purge_legacy',
          storage_backend: 'b2',
          b2_object_key: b2ObjectKey,
          size: 1234,
        },
      },
      { upsert: true }
    );
    const pauseB2 = await fetch(`${baseUrl}/api/cloud/providers/b2_emergency`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ enabled: false }),
    });
    assert.equal(pauseB2.status, 200);
    const b2PurgeRes = await fetch(`${baseUrl}/api/cloud/providers/b2_emergency/purge`, {
      method: 'POST',
      headers: { Cookie: cookie },
    });
    assert.equal(b2PurgeRes.status, 200);
    const b2PurgeJson = await b2PurgeRes.json();
    assert.equal(b2PurgeJson.deletedCount, 1);
    assert.equal(b2PurgeJson.deletedBytes, 1234);
    assert.equal(deletedB2Urls.length, 1);
    assert.ok(deletedB2Urls[0].includes('b2_purge_legacy.clde2'));
    const purgedB2Doc = await cacheCol.findOne({ id: `${paired.deviceId}:internal:b2_purge_legacy` });
    assert.equal(purgedB2Doc.b2_object_key, undefined);
    assert.equal(purgedB2Doc.storage_backend, 'agent');
    const resumeB2 = await fetch(`${baseUrl}/api/cloud/providers/b2_emergency`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ enabled: true }),
    });
    assert.equal(resumeB2.status, 200);

    await cacheCol.updateOne(
      { id: `${paired.deviceId}:internal:b2_purge_legacy` },
      {
        $set: {
          storage_backend: 'b2',
          b2_object_key: b2ObjectKey,
        },
      }
    );
    failNextB2Delete = true;
    const failedB2PurgeRes = await fetch(`${baseUrl}/api/cloud/providers/b2_emergency/purge`, {
      method: 'POST',
      headers: { Cookie: cookie },
    });
    assert.equal(failedB2PurgeRes.status, 502);
    const failedPurgeDoc = await cacheCol.findOne({ id: `${paired.deviceId}:internal:b2_purge_legacy` });
    assert.equal(failedPurgeDoc.b2_object_key, b2ObjectKey);
    await cacheCol.deleteOne({ id: `${paired.deviceId}:internal:b2_purge_legacy` });

    // B2 usage excludes other users and unrelated Drive head/tail metadata.
    await cacheCol.insertOne({
      id: `${paired.deviceId}:internal:drive_only`,
      user_id: userId,
      storage_backend: 'hybrid',
      drive_head_id: 'drive-head',
      video_cache_size: 9876,
    });
    await cacheCol.insertOne({
      id: `${paired.deviceId}:internal:other_user_b2`,
      user_id: 'another-user',
      storage_backend: 'b2',
      size: 4321,
    });
    await cacheCol.insertOne({
      id: `${paired.deviceId}:internal:stale_b2_metadata`,
      user_id: userId,
      storage_backend: 'b2',
      size: 5678,
    });
    const usageRes = await fetch(`${baseUrl}/api/delivery/usage`, { headers: { Cookie: cookie } });
    assert.equal(usageRes.status, 200);
    const usageJson = await usageRes.json();
    assert.equal(usageJson.b2.activeBytes, 0);
    assert.equal(usageJson.b2.headTailCount, 0);
    assert.equal(usageJson.b2.fullObjectCount, 0);
    await cacheCol.deleteMany({
      id: {
        $in: [
          `${paired.deviceId}:internal:drive_only`,
          `${paired.deviceId}:internal:other_user_b2`,
          `${paired.deviceId}:internal:stale_b2_metadata`,
        ],
      },
    });

    // 3. B2 Status
    const statusRes = await fetch(`${baseUrl}/api/transfers/b2/status`, {
      headers: { Cookie: cookie },
    });
    assert.equal(statusRes.status, 200);
    const statusJson = await statusRes.json();
    assert.equal(statusJson.enabled, true);
    assert.equal(statusJson.usedBytes, 0);
    assert.equal(statusJson.quotaBytes, 5 * 1024 * 1024);

    // 4. B2 upload-init + upload-complete (e2ee-v2)
    const initRes = await fetch(`${baseUrl}/api/transfers/b2/upload-init`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId: paired.deviceId,
        volumeKey: 'internal',
        fileId: 'vid_v2_001',
        totalSize: 2 * 1024 * 1024,
      }),
    });
    assert.equal(initRes.status, 201);
    const initJson = await initRes.json();
    assert.ok(initJson.uploadUrl.includes('X-Amz-Signature='));

    const compRes = await fetch(`${baseUrl}/api/transfers/b2/upload-complete`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId: paired.deviceId,
        volumeKey: 'internal',
        fileId: 'vid_v2_001',
        objectKey: initJson.objectKey,
        wrappedFek: 'wrapped_fek_cipher',
        encryptedMeta: 'encrypted_meta_cipher',
        keyVersion: 1,
        totalSize: 2 * 1024 * 1024,
        plainSize: 2 * 1024 * 1024 - 80,
      }),
    });
    assert.equal(compRes.status, 201);

    // 5. B2 download-url returns presigned GET + e2ee-v2 metadata
    const dlRes = await fetch(
      `${baseUrl}/api/transfers/b2/download-url?deviceId=${paired.deviceId}&volumeKey=internal&fileId=vid_v2_001`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(dlRes.status, 200);
    const dlJson = await dlRes.json();
    assert.equal(dlJson.encryptionVersion, 'e2ee-v2');
    assert.ok(dlJson.downloadUrl.includes('X-Amz-Signature='));

    // 6. Quota enforcement blocks upload exceeding B2_MAX_QUOTA_BYTES (5 MiB)
    const quotaRes = await fetch(`${baseUrl}/api/transfers/b2/upload-init`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId: paired.deviceId,
        volumeKey: 'internal',
        fileId: 'vid_v2_too_big',
        totalSize: 4 * 1024 * 1024,
      }),
    });
    assert.equal(quotaRes.status, 507);
    const quotaJson = await quotaRes.json();
    assert.equal(quotaJson.code, 'STORAGE_QUOTA_EXCEEDED');

    // 7. Hybrid Head+Tail + STAGE_TO_B2 + zero-duplicate MongoDB doc test
    const ws = new WebSocket(`ws://127.0.0.1:${port}/ws/agent`);
    await new Promise((resolve, reject) => { ws.once('open', resolve); ws.once('error', reject); });
    const regAckP = new Promise((resolve) => {
      ws.on('message', function onM(raw, isBin) {
        if (isBin) return;
        const m = JSON.parse(raw.toString('utf8'));
        if (m.type === MSG.DEVICE_REGISTER_ACK) { ws.off('message', onM); resolve(m); }
      });
    });
    ws.send(JSON.stringify({
      protocolVersion: '1.0',
      type: MSG.DEVICE_REGISTER,
      requestId: 'r1',
      deviceId: paired.deviceId,
      deviceToken: paired.deviceToken,
      deviceName: 'Redmi Unified',
      agentVersion: '1.0.0',
      volumes: [],
    }));
    const regAck = await regAckP;
    assert.equal(regAck.status, 'ok');

    // Insert 10-chunk video metadata (e2ee-v2 on Agent)
    const plainChunk = 1024 * 1024;
    const totalChunks = 10;
    const plainSize = totalChunks * plainChunk;
    const cipherSize = totalChunks * (plainChunk + 40);
    await cacheCol.updateOne(
      { id: `${paired.deviceId}:internal:vid_hybrid_001` },
      {
        $set: {
          id: `${paired.deviceId}:internal:vid_hybrid_001`,
          user_id: (await cacheCol.findOne({ entry_id: 'vid_v2_001' })).user_id,
          device_id: paired.deviceId,
          volume_key: 'internal',
          entry_id: 'vid_hybrid_001',
          parent_id: 'root',
          relative_path: '.cloudora-vault/vid_hybrid_001.clde2',
          storage_backend: 'agent',
          is_dir: false,
          size: cipherSize,
          plain_size: plainSize,
          chunk_size: plainChunk,
          encryption_version: 'e2ee-v2',
          key_version: 1,
          wrapped_fek: 'wfek_hybrid',
          encrypted_meta: 'emeta_hybrid',
          cached_at: new Date(),
        },
      },
      { upsert: true }
    );

    const b2VideoCacheRole = await fetch(`${baseUrl}/api/cloud/providers/b2_emergency`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ enabled: true, mode: 'video_cache' }),
    });
    assert.equal(b2VideoCacheRole.status, 200);

    const htInit = await fetch(`${baseUrl}/api/transfers/b2/headtail-init`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ deviceId: paired.deviceId, fileId: 'vid_hybrid_001', headTailSize: 1024 }),
    });
    assert.equal(htInit.status, 201);
    const htInitJson = await htInit.json();
    assert.ok(htInitJson.headKey.endsWith('.ht.clde2'));

    const htComp = await fetch(`${baseUrl}/api/transfers/b2/headtail-complete`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId: paired.deviceId,
        volumeKey: 'internal',
        fileId: 'vid_hybrid_001',
        headKey: htInitJson.headKey,
        headSize: 1024,
        headChunkCount: 4,
        tailChunkIndex: 9,
      }),
    });
    assert.equal(htComp.status, 200);

    // Verify ZERO duplicate MongoDB docs for vid_hybrid_001
    const docCount = await cacheCol.countDocuments({ entry_id: 'vid_hybrid_001' });
    assert.equal(docCount, 1);

    // Verify quality=standard serves cache-only without STAGE_TO_B2, while quality=original dispatches STAGE_TO_B2 for chunks 4..8
    const stageRpcP = new Promise((resolve) => {
      ws.on('message', function onM(raw, isBin) {
        if (isBin) return;
        const m = JSON.parse(raw.toString('utf8'));
        if (m.type === MSG.STAGE_TO_B2) { ws.off('message', onM); resolve(m); }
      });
    });
    const stdHeadPlanRes = await fetch(
      `${baseUrl}/api/transfers/b2/stream-plan?deviceId=${paired.deviceId}&volumeKey=internal&fileId=vid_hybrid_001&quality=standard`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(stdHeadPlanRes.status, 200);
    const stdHeadPlan = await stdHeadPlanRes.json();
    assert.equal(stdHeadPlan.mode, 'preview_only');
    assert.equal(stdHeadPlan.cacheOnly, true);
    assert.equal(stdHeadPlan.stageStatus, 'not_needed');
    assert.ok(stdHeadPlan.headTailUrl.includes('X-Amz-Signature='));

    const planRes = await fetch(
      `${baseUrl}/api/transfers/b2/stream-plan?deviceId=${paired.deviceId}&volumeKey=internal&fileId=vid_hybrid_001&quality=original`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(planRes.status, 200);
    const plan = await planRes.json();
    assert.equal(plan.stageStatus, 'staging');
    assert.equal(plan.stageStartChunk, 4);
    assert.equal(plan.stageEndChunk, 8);
    assert.ok(plan.headTailUrl.includes('X-Amz-Signature='));
    assert.ok(plan.stageUrl.includes('X-Amz-Signature='));

    const stageRpc = await stageRpcP;
    assert.equal(stageRpc.startByte, 4 * (plainChunk + 40));
    assert.equal(stageRpc.endByte, 9 * (plainChunk + 40) - 1);

    // 8. Small video (<= 70 MB, all chunks in B2) returns stageStatus = 'not_needed'
    await cacheCol.updateOne(
      { id: `${paired.deviceId}:internal:vid_small_001` },
      {
        $set: {
          id: `${paired.deviceId}:internal:vid_small_001`,
          user_id: (await cacheCol.findOne({ entry_id: 'vid_v2_001' })).user_id,
          device_id: paired.deviceId,
          volume_key: 'internal',
          entry_id: 'vid_small_001',
          parent_id: 'root',
          relative_path: '.cloudora-vault/vid_small_001.clde2',
          storage_backend: 'hybrid',
          b2_head_key: 'u/d/vid_small_001.ht.clde2',
          b2_head_size: 4 * 1024 * 1024,
          b2_head_chunks: 4,
          b2_tail_chunk_index: -1,
          size: 4 * (plainChunk + 40),
          plain_size: 4 * plainChunk,
          chunk_size: plainChunk,
          encryption_version: 'e2ee-v2',
          key_version: 1,
          wrapped_fek: 'wfek_small',
          encrypted_meta: 'emeta_small',
          cached_at: new Date(),
        },
      },
      { upsert: true }
    );
    const smallPlanRes = await fetch(
      `${baseUrl}/api/transfers/b2/stream-plan?deviceId=${paired.deviceId}&volumeKey=internal&fileId=vid_small_001`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(smallPlanRes.status, 200);
    const smallPlan = await smallPlanRes.json();
    assert.equal(smallPlan.stageStatus, 'not_needed');

    // 9. 360p Preview (isPreview: true): quality=standard serves B2 preview without staging, quality=original stages full original from chunk 0
    await cacheCol.updateOne(
      { id: `${paired.deviceId}:internal:vid_prev_001` },
      {
        $set: {
          id: `${paired.deviceId}:internal:vid_prev_001`,
          user_id: (await cacheCol.findOne({ entry_id: 'vid_v2_001' })).user_id,
          device_id: paired.deviceId,
          volume_key: 'internal',
          entry_id: 'vid_prev_001',
          parent_id: 'root',
          relative_path: '.cloudora-vault/vid_prev_001.clde2',
          storage_backend: 'agent',
          is_dir: false,
          size: cipherSize,
          plain_size: plainSize,
          chunk_size: plainChunk,
          encryption_version: 'e2ee-v2',
          key_version: 1,
          wrapped_fek: 'wfek_prev',
          encrypted_meta: 'emeta_prev',
          cached_at: new Date(),
        },
      },
      { upsert: true }
    );
    const prevComp = await fetch(`${baseUrl}/api/transfers/b2/headtail-complete`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId: paired.deviceId,
        volumeKey: 'internal',
        fileId: 'vid_prev_001',
        headKey: `video-cache/${(await cacheCol.findOne({ entry_id: 'vid_v2_001' })).user_id}/${paired.deviceId}/vid_prev_001.ht.clde2`,
        headSize: 3 * (plainChunk + 40),
        headChunkCount: 3,
        tailChunkIndex: -1,
        isPreview: true,
        isPartialPreview: true,
      }),
    });
    assert.equal(prevComp.status, 200);

    const stdPlanRes = await fetch(
      `${baseUrl}/api/transfers/b2/stream-plan?deviceId=${paired.deviceId}&volumeKey=internal&fileId=vid_prev_001&quality=standard`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(stdPlanRes.status, 200);
    const stdPlan = await stdPlanRes.json();
    assert.equal(stdPlan.isPreview, true);
    assert.equal(stdPlan.isPartialPreview, true);
    assert.equal(stdPlan.stageStatus, 'not_needed');

    const contStageRpcP = new Promise((resolve) => {
      ws.on('message', function onM(raw, isBin) {
        if (isBin) return;
        const m = JSON.parse(raw.toString('utf8'));
        if (m.type === MSG.STAGE_TO_B2 && m.fileId === 'vid_prev_001') { ws.off('message', onM); resolve(m); }
      });
    });
    const contPlanRes = await fetch(
      `${baseUrl}/api/transfers/b2/stream-plan?deviceId=${paired.deviceId}&volumeKey=internal&fileId=vid_prev_001&quality=standard&mode=continue`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(contPlanRes.status, 200);
    const contPlan = await contPlanRes.json();
    assert.equal(contPlan.isPreview, false);
    assert.equal(contPlan.stageStatus, 'staging');
    assert.equal(contPlan.stageStartChunk, 0);
    assert.equal(contPlan.stageEndChunk, 9);
    const contStageRpc = await contStageRpcP;
    assert.equal(contStageRpc.startByte, 0);

    // Clear stage timestamp so quality=original also triggers fresh STAGE_TO_B2
    await cacheCol.updateOne({ entry_id: 'vid_prev_001' }, { $unset: { b2_stage_key: '', b2_stage_at: '' } });

    const origStageRpcP = new Promise((resolve) => {
      ws.on('message', function onM(raw, isBin) {
        if (isBin) return;
        const m = JSON.parse(raw.toString('utf8'));
        if (m.type === MSG.STAGE_TO_B2 && m.fileId === 'vid_prev_001') { ws.off('message', onM); resolve(m); }
      });
    });
    const origPlanRes = await fetch(
      `${baseUrl}/api/transfers/b2/stream-plan?deviceId=${paired.deviceId}&volumeKey=internal&fileId=vid_prev_001&quality=original`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(origPlanRes.status, 200);
    const origPlan = await origPlanRes.json();
    assert.equal(origPlan.isPreview, false);
    assert.equal(origPlan.stageStatus, 'staging');
    assert.equal(origPlan.stageStartChunk, 0);
    assert.equal(origPlan.stageEndChunk, 9);
    const origStageRpc = await origStageRpcP;
    assert.equal(origStageRpc.startByte, 0);

    // 10. Delete cascades to Agent (live + offline queue), file_metadata_cache, file_thumbnails, and shared_links
    const thumbsCol = await col('file_thumbnails');
    const sharesCol = await col('shared_links');
    await thumbsCol.insertOne({ id: `${paired.deviceId}:internal:vid_prev_001`, entry_id: 'vid_prev_001', thumb: 'x' });
    await sharesCol.insertOne({ token: 'tok_del_1', device_id: paired.deviceId, file_id: 'vid_prev_001' });

    const delRpcP = new Promise((resolve) => {
      ws.on('message', function onM(raw, isBin) {
        if (isBin) return;
        const m = JSON.parse(raw.toString('utf8'));
        if (m.type === MSG.DELETE_FILE && m.path === '.cloudora-vault/vid_prev_001.clde2') {
          ws.send(JSON.stringify({ type: MSG.DELETE_FILE_RESULT, requestId: m.requestId, status: 'ok' }));
          ws.off('message', onM);
          resolve(m);
        }
      });
    });
    const delRes = await fetch(`${baseUrl}/api/files`, {
      method: 'DELETE',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ deviceId: paired.deviceId, volumeKey: 'internal', entryId: 'vid_prev_001' }),
    });
    assert.equal(delRes.status, 200);
    await delRpcP;
    assert.equal(await cacheCol.findOne({ entry_id: 'vid_prev_001' }), null);
    assert.equal(await thumbsCol.findOne({ entry_id: 'vid_prev_001' }), null);
    assert.equal(await sharesCol.findOne({ file_id: 'vid_prev_001' }), null);

    // Offline delete queues in pending_agent_deletes
    ws.terminate();
    await new Promise((r) => setTimeout(r, 100));
    const offDelRes = await fetch(`${baseUrl}/api/files`, {
      method: 'DELETE',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ deviceId: paired.deviceId, volumeKey: 'internal', entryId: 'vid_small_001' }),
    });
    assert.equal(offDelRes.status, 200);
    assert.equal(await cacheCol.findOne({ entry_id: 'vid_small_001' }), null);
    const pendingDelCol = await col('pending_agent_deletes');
    const queued = await pendingDelCol.findOne({ device_id: paired.deviceId, path: '.cloudora-vault/vid_small_001.clde2' });
    assert.ok(queued, 'Expected offline delete to be queued in pending_agent_deletes');

    console.log('✅ All 12 Backblaze B2, Hybrid 1-min Preview/Original, Delete Cascade & Unified Auto-Pair Tests PASSED!');
  } finally {
    await shutdown();
  }
}

runTests().catch((err) => {
  console.error('❌ B2 test failed:', err);
  process.exit(1);
});
