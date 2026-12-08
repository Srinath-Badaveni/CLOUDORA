import assert from 'node:assert/strict';
import WebSocket from 'ws';

process.env.USE_INMEMORY_DB = 'true';
process.env.NODE_ENV = 'test';
process.env.SESSION_SECRET = 'test-single-retrieve-upload-secret';

const { createAppServer } = await import('../src/index.js');
const { col } = await import('../src/db/mongo.js');

const { server } = await createAppServer();
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const port = server.address().port;
const baseUrl = `http://127.0.0.1:${port}`;
const wsUrl = `ws://127.0.0.1:${port}/ws/agent`;

let agentWs = null;

try {
  // 1. Register user & pair device
  const regRes = await fetch(`${baseUrl}/api/auth/register`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      email: 'single_retrieve@cloudora.test',
      password: 'StrongPassword!99',
      displayName: 'Single Retrieve User',
    }),
  });
  assert.equal(regRes.status, 201);
  const cookie = regRes.headers.get('set-cookie').split(';')[0];

  const pairRes = await fetch(`${baseUrl}/api/devices/pair`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ deviceName: 'Agent Phone' }),
  });
  assert.equal(pairRes.status, 201);
  const { code } = await pairRes.json();
  const compRes = await fetch(`${baseUrl}/api/devices/complete-pairing`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ code, deviceName: 'Agent Phone' }),
  });
  assert.equal(compRes.status, 201);
  const { deviceId, deviceToken } = await compRes.json();

  // 2. Connect mock Google Drive configured specifically as agent_retrieve
  const gRes = await fetch(`${baseUrl}/api/cloud/google-drive/connect-token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({
      email: 'retrieve@gmail.com',
      label: 'Retrieve Drive',
      refreshToken: 'mock_refresh_ret',
      mockAccessToken: 'mock_access_ret',
      mode: 'agent_retrieve',
      limitBytes: 100 * 1024 * 1024,
      reservedScratchBytes: 20 * 1024 * 1024,
      skipVerify: true,
    }),
  });
  assert.equal(gRes.status, 201);
  const { accountId: driveAccountId } = await gRes.json();

  // 3. Connect Agent WebSocket & count STAGE_TO_DRIVE_ON_DEMAND dispatches
  const receivedStages = [];
  agentWs = new WebSocket(wsUrl);
  await new Promise((resolve, reject) => {
    agentWs.on('open', () => {
      agentWs.send(
        JSON.stringify({
          protocolVersion: '1.0',
          type: 'DEVICE_REGISTER',
          requestId: 'reg-1',
          deviceId,
          deviceToken,
        })
      );
    });
    agentWs.on('message', (raw) => {
      const msg = JSON.parse(raw.toString('utf8'));
      if (msg.type === 'DEVICE_REGISTER_ACK') resolve();
      if (msg.type === 'STAGE_TO_DRIVE_ON_DEMAND') receivedStages.push(msg);
    });
    agentWs.on('error', reject);
  });

  // 4. Register agent-only encrypted files (NOT yet in Drive)
  const regBatch = await fetch(`${baseUrl}/api/files/e2ee/batch`, {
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
          entryId: 'photo_single_1',
          parentId: 'root',
          relativePath: '.cloudora-vault/photo_single_1.clde3',
          size: 2048,
          plainSize: 1900,
          encryptionVersion: 'e2ee-v3',
          wrappedFek: 'mock_fek_1',
          encryptedMeta: 'mock_meta_1',
          streamHeader: 'mock_hdr_1',
          onAgent: true,
        },
        {
          isDir: false,
          entryId: 'photo_single_2',
          parentId: 'root',
          relativePath: '.cloudora-vault/photo_single_2.clde3',
          size: 4096,
          plainSize: 3900,
          encryptionVersion: 'e2ee-v3',
          wrappedFek: 'mock_fek_2',
          encryptedMeta: 'mock_meta_2',
          streamHeader: 'mock_hdr_2',
          onAgent: true,
        },
      ],
    }),
  });
  assert.equal(regBatch.status, 201);

  // 5. Fire 4 concurrent POST /api/transfers/on-demand-stage calls simultaneously
  const concurrentRes = await Promise.all(
    Array.from({ length: 4 }, () =>
      fetch(`${baseUrl}/api/transfers/on-demand-stage`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Cookie: cookie },
        body: JSON.stringify({
          deviceId,
          volumeKey: 'internal',
          fileId: 'photo_single_1',
        }),
      }).then(async (r) => ({ status: r.status, body: await r.json() }))
    )
  );

  for (const r of concurrentRes) {
    assert.equal(r.status, 202);
    assert.equal(r.body.ok, true);
  }
  const uniqueReqIds = new Set(concurrentRes.map((r) => r.body.requestId));
  assert.equal(uniqueReqIds.size, 1, 'All 4 concurrent stage requests must share one requestId');
  await new Promise((r) => setTimeout(r, 80));
  assert.equal(receivedStages.length, 1, 'Agent phone must receive ONLY 1 STAGE_TO_DRIVE_ON_DEMAND');

  const singleReqId = concurrentRes[0].body.requestId;

  // 6. Complete the single upload once via Agent (/on-demand-complete + STAGE_TO_DRIVE_RESULT)
  const completeRes = await fetch(`${baseUrl}/api/transfers/on-demand-complete`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'x-device-id': deviceId,
      'x-device-token': deviceToken,
    },
    body: JSON.stringify({
      deviceId,
      volumeKey: 'internal',
      fileId: 'photo_single_1',
      requestId: singleReqId,
      provider: 'gdrive',
      driveAccountId,
      driveFileId: 'drv_file_once_1',
      size: 2048,
      isSegmentedWindow: false,
      offset: 0,
    }),
  });
  assert.equal(completeRes.status, 200);
  agentWs.send(
    JSON.stringify({
      protocolVersion: '1.0',
      type: 'STAGE_TO_DRIVE_RESULT',
      requestId: singleReqId,
      status: 'ok',
    })
  );
  await new Promise((r) => setTimeout(r, 50));

  // 7. Calling /on-demand-stage AGAIN after completion must return alreadyReady without touching Agent
  const afterComplete = await fetch(`${baseUrl}/api/transfers/on-demand-stage`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({
      deviceId,
      volumeKey: 'internal',
      fileId: 'photo_single_1',
    }),
  });
  assert.equal(afterComplete.status, 200);
  const afterJson = await afterComplete.json();
  assert.equal(afterJson.alreadyReady, true);
  assert.equal(afterJson.driveFileId, 'drv_file_once_1');
  assert.equal(receivedStages.length, 1, 'Must still be ONLY 1 upload to Retrieve Drive after completion');

  // 8. Check DB cache doc holds exactly one Drive reference
  const cacheCol = await col('file_metadata_cache');
  const cachedDoc = await cacheCol.findOne({ id: `${deviceId}:internal:photo_single_1` });
  assert.equal(cachedDoc.drive_file_id, 'drv_file_once_1');

  // 8b. Simulate deleted file on Cloud (client reports forceRestage + missingOnCloud) -> cleans stale drive_file_id and re-uploads ONCE
  const beforeRestageCount = receivedStages.length;
  const restageRes = await fetch(`${baseUrl}/api/transfers/on-demand-stage`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({
      deviceId,
      volumeKey: 'internal',
      fileId: 'photo_single_1',
      forceRestage: true,
      missingOnCloud: true,
    }),
  });
  assert.equal(restageRes.status, 202);
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(receivedStages.length - beforeRestageCount, 1, 'Deleted cloud copy must trigger exactly 1 re-upload from Agent');
  const clearedDoc = await cacheCol.findOne({ id: `${deviceId}:internal:photo_single_1` });
  assert.equal(clearedDoc.drive_file_id, undefined, 'Stale deleted drive_file_id should be cleared before new completion');

  // 9. Verify concurrent /on-demand-stage on photo_single_2 dispatches only once even while pending
  const stageCountBefore2 = receivedStages.length;
  const p2List = await Promise.all([
    fetch(`${baseUrl}/api/transfers/on-demand-stage`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ deviceId, volumeKey: 'internal', fileId: 'photo_single_2' }),
    }).then((r) => r.json()),
    fetch(`${baseUrl}/api/transfers/on-demand-stage`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ deviceId, volumeKey: 'internal', fileId: 'photo_single_2' }),
    }).then((r) => r.json()),
  ]);
  assert.equal(p2List[0].requestId, p2List[1].requestId);
  await new Promise((r) => setTimeout(r, 60));
  assert.equal(receivedStages.length - stageCountBefore2, 1, 'Second file concurrent stages must dispatch only once');

  console.log('single_retrieve_upload.test.js PASSED');
} catch (err) {
  console.error('single_retrieve_upload.test.js FAILED:', err);
  process.exitCode = 1;
} finally {
  if (agentWs) {
    try { agentWs.terminate(); } catch {}
  }
  server.closeAllConnections?.();
  await new Promise((resolve) => server.close(resolve));
  process.exit(process.exitCode || 0);
}
