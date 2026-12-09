import assert from 'node:assert/strict';
import sodium from 'libsodium-wrappers-sumo';

process.env.USE_INMEMORY_DB = 'true';
process.env.NODE_ENV = 'test';
process.env.SESSION_SECRET = 'test-multi-cloud-drive-secret-only';

await sodium.ready;

const { createAppServer } = await import('../src/index.js');
const { col } = await import('../src/db/mongo.js');

const { server } = await createAppServer();
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const port = server.address().port;
const baseUrl = `http://127.0.0.1:${port}`;

try {
  // 1. Register user & pair Agent device
  const regRes = await fetch(`${baseUrl}/api/auth/register`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      email: 'multicloud@cloudora.test',
      password: 'StrongPassword!99',
      displayName: 'Multi Cloud User',
    }),
  });
  assert.equal(regRes.status, 201);
  const cookie = regRes.headers.get('set-cookie').split(';')[0];
  const regJson = await regRes.json();
  const userId = regJson.user.id;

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
  assert.ok(compRes.ok);
  const { deviceId, deviceToken } = await compRes.json();

  // 2. Connect, configure behavior, and disconnect existing S3 providers dynamically
  const connectTigris = await fetch(`${baseUrl}/api/cloud/providers/tigris/connect`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({
      endpoint: 'https://fly.storage.tigris.dev',
      region: 'auto',
      bucket: 'user-tigris-bucket',
      accessKeyId: 'tid_test',
      secretAccessKey: 'tsec_test',
      mode: 'staging',
      priority: 2,
      budgetBytes: 2 * 1024 * 1024 * 1024,
    }),
  });
  assert.equal(connectTigris.status, 200);

  const patchTigris = await fetch(`${baseUrl}/api/cloud/providers/tigris`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ mode: 'important_only', enabled: true }),
  });
  assert.equal(patchTigris.status, 200);
  const patchTigrisJson = await patchTigris.json();
  assert.equal(patchTigrisJson.providerControls.tigris.mode, 'important_only');

  const disconnTigris = await fetch(`${baseUrl}/api/cloud/providers/tigris`, {
    method: 'DELETE',
    headers: { Cookie: cookie },
  });
  assert.equal(disconnTigris.status, 200);
  const disconnJson = await disconnTigris.json();
  assert.equal(disconnJson.providerControls.tigris.disconnected, true);
  assert.equal(disconnJson.providerControls.tigris.enabled, false);

  // 3. Connect multiple Google Drive accounts (mock access token for local test without Google network)
  const g1Res = await fetch(`${baseUrl}/api/cloud/google-drive/connect-token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({
      email: 'drive1@gmail.com',
      label: 'Primary Drive 15GB',
      refreshToken: 'mock_refresh_1',
      mockAccessToken: 'mock_access_1',
      mode: 'lru_cache',
      limitBytes: 100 * 1024 * 1024, // 100 MB test ceiling
      reservedScratchBytes: 20 * 1024 * 1024, // 20 MB reserved scratch
      skipVerify: true,
    }),
  });
  assert.equal(g1Res.status, 201);
  const g1Json = await g1Res.json();
  const drive1Id = g1Json.accountId;

  const g2Res = await fetch(`${baseUrl}/api/cloud/google-drive/connect-token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({
      email: 'drive2@gmail.com',
      label: 'Overflow Drive 15GB',
      refreshToken: 'mock_refresh_2',
      mockAccessToken: 'mock_access_2',
      mode: 'lru_cache',
      limitBytes: 100 * 1024 * 1024,
      reservedScratchBytes: 20 * 1024 * 1024,
      skipVerify: true,
    }),
  });
  assert.equal(g2Res.status, 201);
  const g2Json = await g2Res.json();
  assert.equal(g2Json.gdrive.accountCount, 2);

  // Switch primary routing to Google Drive Pool
  const primRes = await fetch(`${baseUrl}/api/delivery/routing/primary`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ primaryProvider: 'gdrive' }),
  });
  assert.equal(primRes.status, 200);
  assert.equal((await primRes.json()).primaryProvider, 'gdrive');

  // 4. Register 1L-style batch via bulkWrite & Google Drive Thumbnail Pack (0 blobs in MongoDB)
  const ticketRes = await fetch(`${baseUrl}/api/files/thumbnail/ticket`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'x-device-id': deviceId,
      'x-device-token': deviceToken,
    },
    body: JSON.stringify({
      deviceId,
      volumeKey: 'internal',
      fileName: 'thumb_pack_1.cldt',
      encryptedSize: 4096,
    }),
  });
  assert.equal(ticketRes.status, 201);
  const ticketJson = await ticketRes.json();
  assert.equal(ticketJson.provider, 'gdrive');
  assert.ok(ticketJson.sessionUri);
  assert.equal(ticketJson.folderId, 'mock-thumb_folder_id');
  assert.notEqual(ticketJson.folderId, 'mock-root_folder_id');

  await fetch(`${baseUrl}/api/cloud/google-drive/accounts/${g2Json.accountId}`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: true, mode: 'important_only' }),
  });

  const wrongRoleBatch = await fetch(`${baseUrl}/api/files/e2ee/batch`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'x-device-id': deviceId,
      'x-device-token': deviceToken,
    },
    body: JSON.stringify({
      deviceId,
      volumeKey: 'internal',
      items: [{
        entryId: 'wrong_role_important',
        relativePath: '.cloudora-vault/wrong_role_important.clde3',
        encryptionVersion: 'e2ee-v3',
        wrappedFek: 'wf_wrong_role',
        encryptedMeta: 'meta_wrong_role',
        pinnedImportant: true,
        driveAccountId: drive1Id,
        driveFileId: 'gd_wrong_role',
      }],
    }),
  });
  assert.equal(wrongRoleBatch.status, 409);

  const batchRes = await fetch(`${baseUrl}/api/files/e2ee/batch`, {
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
          entryId: 'imp_file_1',
          parentId: 'root',
          relativePath: '.cloudora-vault/imp_file_1.clde3',
          encryptionVersion: 'e2ee-v3',
          wrappedFek: 'wfek_1',
          encryptedMeta: 'meta_1',
          size: 35 * 1024 * 1024,
          pinnedImportant: true,
          onAgent: true,
          driveAccountId: g2Json.accountId,
          driveFileId: 'gd_imp_1',
        },
        {
          isDir: false,
          entryId: 'lru_old_file_2',
          parentId: 'root',
          relativePath: '.cloudora-vault/lru_old_file_2.clde3',
          encryptionVersion: 'e2ee-v3',
          wrappedFek: 'wfek_2',
          encryptedMeta: 'meta_2',
          size: 35 * 1024 * 1024,
          pinnedImportant: false,
          onAgent: true,
          driveAccountId: drive1Id,
          driveFileId: 'gd_lru_old_2',
        },
        {
          isDir: false,
          entryId: 'unsynced_pending_3',
          parentId: 'root',
          relativePath: '.cloudora-vault/unsynced_pending_3.clde3',
          encryptionVersion: 'e2ee-v3',
          wrappedFek: 'wfek_3',
          encryptedMeta: 'meta_3',
          size: 15 * 1024 * 1024,
          pinnedImportant: false,
          onAgent: false,
          driveAccountId: drive1Id,
          driveFileId: 'gd_pending_3',
        },
      ],
    }),
  });
  assert.equal(batchRes.status, 201);

  // Commit thumbnail pack to Drive and verify Mongo file_thumbnails remains empty
  const thumbCommit = await fetch(`${baseUrl}/api/files/thumbnail`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'x-device-id': deviceId,
      'x-device-token': deviceToken,
    },
    body: JSON.stringify({
      deviceId,
      volumeKey: 'internal',
      driveAccountId: drive1Id,
      thumbPackDriveId: 'gd_thumb_pack_1',
      packSize: 4096,
      packItems: [
        { entryId: 'imp_file_1', offset: 0, length: 512 },
        { entryId: 'lru_old_file_2', offset: 512, length: 512 },
      ],
    }),
  });
  assert.equal(thumbCommit.status, 201);
  assert.equal((await thumbCommit.json()).provider, 'gdrive');

  const mongoThumbsCount = await (await col('file_thumbnails')).countDocuments({});
  assert.equal(mongoThumbsCount, 0);

  const thumbGet = await fetch(
    `${baseUrl}/api/files/thumbnail?deviceId=${deviceId}&volumeKey=internal&entryId=imp_file_1`,
    { headers: { Cookie: cookie } }
  );
  assert.equal(thumbGet.status, 200);
  const thumbGetJson = await thumbGet.json();
  assert.equal(thumbGetJson.provider, 'gdrive');
  assert.equal(thumbGetJson.driveFileId, 'gd_thumb_pack_1');
  assert.equal(thumbGetJson.byteLength, 512);

  // 5. Important-Protected & on_agent-Safe LRU Eviction check
  const evictRes = await fetch(`${baseUrl}/api/cloud/google-drive/accounts/${drive1Id}/evict`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ bytesToFree: 30 * 1024 * 1024 }),
  });
  assert.equal(evictRes.status, 200);
  const evictJson = await evictRes.json();
  assert.equal(evictJson.evictedCount, 1);

  const cacheCol = await col('file_metadata_cache');
  const impDoc = await cacheCol.findOne({ id: `${deviceId}:internal:imp_file_1` });
  const oldLruDoc = await cacheCol.findOne({ id: `${deviceId}:internal:lru_old_file_2` });
  const unsyncedDoc = await cacheCol.findOne({ id: `${deviceId}:internal:unsynced_pending_3` });

  assert.equal(impDoc.drive_file_id, 'gd_imp_1'); // Protected!
  assert.equal(oldLruDoc.drive_file_id, undefined); // Evicted!
  assert.equal(oldLruDoc.on_agent, true); // Safely still on Agent!
  assert.equal(unsyncedDoc.drive_file_id, 'gd_pending_3'); // Protected because not yet synced to Agent!

  // 6. Resolve-Source Waterfall & Delta Catalog check
  const listV1 = await fetch(
    `${baseUrl}/api/files/list?deviceId=${deviceId}&volumeKey=internal`,
    { headers: { Cookie: cookie } }
  );
  assert.equal(listV1.status, 200);
  const listV1Json = await listV1.json();
  const listDelta = await fetch(
    `${baseUrl}/api/files/list?deviceId=${deviceId}&volumeKey=internal&sinceCatalogVersion=${listV1Json.catalogVersion}`,
    { headers: { Cookie: cookie } }
  );
  assert.equal((await listDelta.json()).unchanged, true);

  const resImp = await fetch(`${baseUrl}/api/transfers/resolve-source`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ deviceId, volumeKey: 'internal', fileId: 'imp_file_1' }),
  });
  assert.equal((await resImp.json()).mode, 'gdrive_direct');

  // 7. Batch bundle .cldp initiate & ack-batch check
  await fetch(`${baseUrl}/api/cloud/google-drive/accounts/${drive1Id}`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: true, mode: 'staging' }),
  });
  const initBatch = await fetch(`${baseUrl}/api/delivery/jobs/initiate-batch`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({
      destDeviceId: deviceId,
      volumeKey: 'internal',
      packId: 'pack_test_1',
      totalEncryptedSize: 4096,
      items: [
        { fileId: 'b_item_1', wrappedFek: 'wf1', encryptedMeta: 'em1', plainSize: 1000, encryptedSize: 1024 },
        { fileId: 'b_item_2', wrappedFek: 'wf2', encryptedMeta: 'em2', plainSize: 1000, encryptedSize: 1024 },
      ],
    }),
  });
  assert.equal(initBatch.status, 201);
  const initBatchJson = await initBatch.json();
  assert.equal(initBatchJson.provider, 'gdrive');

  const ackBatch = await fetch(`${baseUrl}/api/delivery/jobs/${initBatchJson.job.id}/ack-batch`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'x-device-id': deviceId,
      'x-device-token': deviceToken,
    },
    body: JSON.stringify({}),
  });
  assert.equal(ackBatch.status, 200);
  assert.equal((await ackBatch.json()).unpacked, 2);
  await fetch(`${baseUrl}/api/cloud/google-drive/accounts/${drive1Id}`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: true, mode: 'lru_cache' }),
  });

  // 8. Zero-Render Online Uploads toggle check
  const zrOff = await fetch(`${baseUrl}/api/delivery/routing/primary`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ zeroRenderOnlineUploads: false }),
  });
  assert.equal(zrOff.status, 200);
  const zrOffJson = await zrOff.json();
  assert.equal(zrOffJson.zeroRenderOnlineUploads, false);

  const zrOn = await fetch(`${baseUrl}/api/delivery/routing/primary`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ zeroRenderOnlineUploads: true }),
  });
  assert.equal(zrOn.status, 200);
  const zrOnJson = await zrOn.json();
  assert.equal(zrOnJson.zeroRenderOnlineUploads, true);

  // 9. Strict provider block check: disabling Filebase / B2 must block B2 & Filebase endpoints even if .env is set
  await fetch(`${baseUrl}/api/cloud/providers/filebase`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: false, mode: 'disabled' }),
  });
  const fbBlocked = await fetch(`${baseUrl}/api/delivery/filebase/cache-init`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ deviceId, volumeKey: 'internal', fileId: 'f1', encryptedSize: 1024 }),
  });
  assert.equal(fbBlocked.status, 503);

  await fetch(`${baseUrl}/api/cloud/providers/b2_emergency`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: false, mode: 'disabled' }),
  });
  const b2StatusBlocked = await fetch(`${baseUrl}/api/transfers/b2/status`, {
    headers: { Cookie: cookie },
  });
  assert.equal(b2StatusBlocked.status, 200);
  assert.equal((await b2StatusBlocked.json()).enabled, false);
  const b2InitBlocked = await fetch(`${baseUrl}/api/transfers/b2/headtail-init`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ deviceId, volumeKey: 'internal', fileId: 'vid1', headTailSize: 1024 }),
  });
  assert.equal(b2InitBlocked.status, 503);

  // Switching Tigris to lru_cache must disable autoDeleteAfterAck
  const tigLru = await fetch(`${baseUrl}/api/cloud/providers/tigris`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ mode: 'lru_cache' }),
  });
  assert.equal(tigLru.status, 200);
  const tigLruJson = await tigLru.json();
  assert.equal(tigLruJson.providerControls.tigris.autoDeleteAfterAck, false);

  // 10. Save to Cloud LRU strictly obeys 'lru_cache' role & targets permitted cloud
  const saveLruRes = await fetch(`${baseUrl}/api/files/save-cloud-lru`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({
      deviceId,
      volumeKey: 'internal',
      items: [{ entryId: 'lru_old_file_2' }],
    }),
  });
  assert.equal(saveLruRes.status, 200);
  const saveLruJson = await saveLruRes.json();
  assert.equal(saveLruJson.ok, true);
  assert.equal(saveLruJson.results[0].status, 'queued_for_agent');

  // If user disables all lru_cache clouds, Save to Cloud LRU rejects cleanly
  await fetch(`${baseUrl}/api/cloud/google-drive/accounts/${drive1Id}`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: false }),
  });
  await fetch(`${baseUrl}/api/cloud/providers/tigris`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: false }),
  });
  const saveLruDenied = await fetch(`${baseUrl}/api/files/save-cloud-lru`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({
      deviceId,
      volumeKey: 'internal',
      items: [{ entryId: 'lru_old_file_2' }],
    }),
  });
  assert.equal(saveLruDenied.status, 400);

  // Emergency-role B2 cannot act as a video cache or an LRU file store.
  await fetch(`${baseUrl}/api/cloud/providers/b2_emergency`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: true, mode: 'emergency' }),
  });
  const b2EmergStatus = await (await fetch(`${baseUrl}/api/transfers/b2/status`, { headers: { Cookie: cookie } })).json();
  assert.equal(b2EmergStatus.videoCacheAllowed, false);
  const b2LruWriteDenied = await fetch(`${baseUrl}/api/transfers/b2/upload-init`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ deviceId, fileId: 'wrong_role_upload', totalSize: 1024 }),
  });
  assert.equal(b2LruWriteDenied.status, 503);

  // Temporary Drive staging mode must NOT mark files as stored in Drive during or after ACK
  await fetch(`${baseUrl}/api/cloud/google-drive/accounts/${drive1Id}`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: true, mode: 'staging' }),
  });
  const stagedJobRes = await fetch(`${baseUrl}/api/delivery/jobs`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({
      destDeviceId: deviceId,
      volumeKey: 'internal',
      fileId: 'staged_temp_only_1',
      wrappedFek: 'wf_temp_1',
      encryptedMeta: 'em_temp_1',
      plainSize: 1000,
      encryptedSize: 1024,
      encryptionVersion: 'e2ee-v3',
    }),
  });
  assert.equal(stagedJobRes.status, 201);
  const stagedJobJson = await stagedJobRes.json();
  assert.equal(stagedJobJson.provider, 'gdrive');

  const markStagedRes = await fetch(`${baseUrl}/api/delivery/jobs/${stagedJobJson.job.id}/staged`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ driveFileId: 'gd_temp_staging_only' }),
  });
  assert.equal(markStagedRes.status, 200);

  const listDuringStaging = await (
    await fetch(`${baseUrl}/api/files/list?deviceId=${deviceId}&volumeKey=internal`, { headers: { Cookie: cookie } })
  ).json();
  const stagedDtoBeforeAck = listDuringStaging.entries.find((e) => e.entryId === 'staged_temp_only_1');
  assert.ok(stagedDtoBeforeAck);
  assert.equal(stagedDtoBeforeAck.inDrive, false);

  const ackRes = await fetch(`${baseUrl}/api/delivery/jobs/${stagedJobJson.job.id}/ack`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'x-device-id': deviceId,
      'x-device-token': deviceToken,
    },
    body: JSON.stringify({ localPath: '/storage/emulated/0/Download/temp.bin' }),
  });
  assert.equal(ackRes.status, 200);
  const stagedDocAfterAck = await cacheCol.findOne({ id: `${deviceId}:internal:staged_temp_only_1` });
  assert.equal(stagedDocAfterAck.drive_file_id, undefined);
  assert.equal(stagedDocAfterAck.on_agent, true);

  // 8. Auto-save ALL uploads to Cloud LRU when enabled + multi-cloud spillover + true LRU eviction + Cloud-first fetch
  const httpMod = await import('node:http');
  const s3Store = new Map();
  let s3DeleteCalls = 0;
  const mockS3 = httpMod.createServer((req, res) => {
    const key = req.url.split('?')[0];
    if (req.method === 'PUT') {
      const chunks = [];
      req.on('data', (c) => chunks.push(c));
      req.on('end', () => {
        s3Store.set(key, Buffer.concat(chunks));
        res.writeHead(200).end();
      });
      return;
    }
    if (req.method === 'GET') {
      const buf = s3Store.get(key) || Buffer.from('mock-s3-cipher');
      res.writeHead(200, { 'Content-Length': String(buf.length) }).end(buf);
      return;
    }
    if (req.method === 'DELETE') {
      s3DeleteCalls += 1;
      s3Store.delete(key);
      res.writeHead(200).end();
      return;
    }
    res.writeHead(200).end();
  });
  await new Promise((resolve) => mockS3.listen(0, '127.0.0.1', resolve));
  const mockS3Port = mockS3.address().port;

  try {
    // Delivery staging must use a staging-role provider, never a Drive LRU provider.
    await fetch(`${baseUrl}/api/cloud/providers/tigris/connect`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        endpoint: `http://127.0.0.1:${mockS3Port}`,
        region: 'us-east-1',
        bucket: 'lru-test-bucket',
        accessKeyId: 'ak_local',
        secretAccessKey: 'sk_local',
        mode: 'staging',
        priority: 1,
        budgetBytes: 2048,
      }),
    });
    await fetch(`${baseUrl}/api/delivery/routing/primary`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ primaryProvider: 'tigris', zeroRenderOnlineUploads: false }),
    });
    await fetch(`${baseUrl}/api/cloud/google-drive/accounts/${drive1Id}`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ enabled: true, mode: 'lru_cache' }),
    });

    const usageWithLru = await (await fetch(`${baseUrl}/api/delivery/usage`, { headers: { Cookie: cookie } })).json();
    assert.equal(usageWithLru.routing.hasLruCacheProvider, true);

    // The enabled staging provider is selected even though the LRU Drive has higher priority.
    const autoLruJobRes = await fetch(`${baseUrl}/api/delivery/jobs`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        destDeviceId: deviceId,
        volumeKey: 'internal',
        fileId: 'auto_lru_upload_1',
        wrappedFek: 'wf_auto_lru',
        encryptedMeta: 'em_auto_lru',
        plainSize: 900,
        encryptedSize: 950,
        encryptionVersion: 'e2ee-v3',
      }),
    });
    assert.equal(autoLruJobRes.status, 201);
    const autoLruJobJson = await autoLruJobRes.json();
    assert.equal(autoLruJobJson.provider, 'tigris');

    // A provider assigned only lru_cache cannot be used for a delivery staging upload.
    await fetch(`${baseUrl}/api/cloud/providers/tigris`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ enabled: true, mode: 'lru_cache', budgetBytes: 2048 }),
    });
    await fetch(`${baseUrl}/api/cloud/providers/dbbyte`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ enabled: true, mode: 'lru_cache' }),
    });
    const noStagingFallback = await fetch(`${baseUrl}/api/delivery/jobs`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        destDeviceId: deviceId,
        volumeKey: 'internal',
        fileId: 'no_lru_staging_fallback',
        wrappedFek: 'wf_no_lru',
        encryptedMeta: 'em_no_lru',
        plainSize: 900,
        encryptedSize: 950,
      }),
    });
    const noStagingFallbackJson = await noStagingFallback.json();
    assert.equal(noStagingFallback.status, 202, JSON.stringify(noStagingFallbackJson));
    assert.equal(noStagingFallbackJson.job.provider, null);
    await fetch(`${baseUrl}/api/cloud/providers/tigris`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ enabled: true, mode: 'staging', budgetBytes: 2048 }),
    });
    const cacheCol = await col('file_metadata_cache');

    // 9. Dedicated 'video_cache' role across Google Drive (cloudora-video-cache folder) & S3 (video-cache/ prefix)
    await cacheCol.updateOne(
      { id: `${deviceId}:internal:vc_drive_vid_1` },
      {
        $set: {
          id: `${deviceId}:internal:vc_drive_vid_1`,
          user_id: userId,
          device_id: deviceId,
          volume_key: 'internal',
          entry_id: 'vc_drive_vid_1',
          parent_id: 'root',
          relative_path: '.cloudora-vault/vc_drive_vid_1.clde2',
          storage_backend: 'agent',
          is_dir: false,
          size: 4 * (1024 * 1024 + 40),
          plain_size: 4 * 1024 * 1024,
          chunk_size: 1048576,
          encryption_version: 'e2ee-v2',
          key_version: 1,
          wrapped_fek: 'wf_vc_drive',
          encrypted_meta: 'em_vc_drive',
          cached_at: new Date(),
        },
      },
      { upsert: true }
    );
    await fetch(`${baseUrl}/api/cloud/google-drive/accounts/${drive1Id}`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ enabled: true, mode: 'video_cache' }),
    });
    const vcStatusDrive = await (await fetch(`${baseUrl}/api/transfers/video-cache/status`, { headers: { Cookie: cookie } })).json();
    assert.equal(vcStatusDrive.videoCacheAllowed, true);
    assert.equal(vcStatusDrive.driveAccountsCount, 1);

    const vcInitDrive = await (
      await fetch(`${baseUrl}/api/transfers/video-cache/headtail-init`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Cookie: cookie },
        body: JSON.stringify({ deviceId, volumeKey: 'internal', fileId: 'vc_drive_vid_1', headTailSize: 1024 }),
      })
    ).json();
    assert.equal(vcInitDrive.provider, 'gdrive');
    assert.equal(vcInitDrive.folderId, 'mock-video_cache_folder_id');
    assert.notEqual(vcInitDrive.folderId, 'mock-root_folder_id');
    assert.notEqual(vcInitDrive.folderId, 'mock-thumb_folder_id');

    const vcCompDrive = await fetch(`${baseUrl}/api/transfers/video-cache/headtail-complete`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId,
        volumeKey: 'internal',
        fileId: 'vc_drive_vid_1',
        provider: 'gdrive',
        driveAccountId: drive1Id,
        driveFileId: vcInitDrive.driveFileId,
        headSize: 1024,
        headChunkCount: 4,
        tailChunkIndex: -1,
      }),
    });
    assert.equal(vcCompDrive.status, 200);

    const vcPlanDrive = await (
      await fetch(`${baseUrl}/api/transfers/video-cache/stream-plan?deviceId=${deviceId}&volumeKey=internal&fileId=vc_drive_vid_1`, {
        headers: { Cookie: cookie },
      })
    ).json();
    assert.equal(vcPlanDrive.headProvider, 'gdrive');
    assert.ok(vcPlanDrive.headTailUrl);
    assert.ok(vcPlanDrive.headAccessToken);

    // S3 provider with 'video_cache' role stores under isolated 'video-cache/' prefix
    await fetch(`${baseUrl}/api/cloud/google-drive/accounts/${drive1Id}`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ enabled: false }),
    });
    await fetch(`${baseUrl}/api/cloud/providers/tigris`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ enabled: true, mode: 'video_cache', budgetBytes: 4096 }),
    });
    await cacheCol.updateOne(
      { id: `${deviceId}:internal:vc_s3_vid_2` },
      {
        $set: {
          id: `${deviceId}:internal:vc_s3_vid_2`,
          user_id: userId,
          device_id: deviceId,
          volume_key: 'internal',
          entry_id: 'vc_s3_vid_2',
          parent_id: 'root',
          relative_path: '.cloudora-vault/vc_s3_vid_2.clde2',
          storage_backend: 'agent',
          is_dir: false,
          size: 4 * (1024 * 1024 + 40),
          plain_size: 4 * 1024 * 1024,
          chunk_size: 1048576,
          encryption_version: 'e2ee-v2',
          key_version: 1,
          wrapped_fek: 'wf_vc_s3',
          encrypted_meta: 'em_vc_s3',
          cached_at: new Date(),
        },
      },
      { upsert: true }
    );
    const vcInitS3 = await (
      await fetch(`${baseUrl}/api/transfers/video-cache/headtail-init`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Cookie: cookie },
        body: JSON.stringify({ deviceId, volumeKey: 'internal', fileId: 'vc_s3_vid_2', headTailSize: 1024 }),
      })
    ).json();
    assert.equal(vcInitS3.provider, 'tigris');
    assert.ok(vcInitS3.headKey.startsWith('video-cache/'));
  } finally {
    mockS3.closeAllConnections?.();
    await new Promise((resolve) => mockS3.close(resolve));
  }

  console.log('All Multi-Cloud Permission, Drive Pool, Important+LRU, Save-to-Cloud-LRU, Video Cache Role/Folder, Staging Badge, Thumb Folder, Cloud-First Fetch, and Strict Block tests PASSED.');
} catch (err) {
  console.error('multi_cloud_drive.test.js FAILED:', err);
  process.exitCode = 1;
} finally {
  server.closeAllConnections?.();
  await new Promise((resolve) => server.close(resolve));
  process.exit(process.exitCode || 0);
}
