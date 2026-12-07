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
  assert.equal((await g2Res.json()).gdrive.accountCount, 2);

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
          driveAccountId: drive1Id,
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

  // Emergency role B2 must NOT enable automatic video head/tail cache unless explicitly set to cache/staging
  await fetch(`${baseUrl}/api/cloud/providers/b2_emergency`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: true, mode: 'emergency' }),
  });
  const b2EmergStatus = await (await fetch(`${baseUrl}/api/transfers/b2/status`, { headers: { Cookie: cookie } })).json();
  assert.equal(b2EmergStatus.videoCacheAllowed, false);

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

  console.log('All Multi-Cloud Permission, Drive Pool, Important+LRU, Save-to-Cloud-LRU, Staging Badge, Thumb Folder, and Strict Block tests PASSED.');
} finally {
  await new Promise((resolve) => server.close(resolve));
  process.exit(0);
}
