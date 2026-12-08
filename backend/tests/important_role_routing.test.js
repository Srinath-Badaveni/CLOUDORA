import assert from 'node:assert/strict';
import http from 'node:http';

process.env.USE_INMEMORY_DB = 'true';
process.env.NODE_ENV = 'test';
process.env.SESSION_SECRET = 'test-important-role-routing-secret';

const { createAppServer } = await import('../src/index.js');
const { col } = await import('../src/db/mongo.js');
const { canStageAgentRetrieve, pruneUntouchedAgentRetrieveCache, selectAgentRetrieveTarget, selectCloudTargetForPurpose, selectStagingProvider } = await import(
  '../src/services/storage/StorageProviderRouter.js'
);
const { recordFlowLog } = await import('../src/services/flowLogger.js');
const { canPickDriveAccountForWrite, pickDriveAccountForWrite } = await import(
  '../src/services/storage/GoogleDrivePoolProvider.js'
);

const { server } = await createAppServer();
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const port = server.address().port;
const baseUrl = `http://127.0.0.1:${port}`;

const mockS3 = http.createServer((req, res) => {
  res.writeHead(200);
  res.end();
});
await new Promise((resolve) => mockS3.listen(0, '127.0.0.1', resolve));
const mockS3Url = `http://127.0.0.1:${mockS3.address().port}`;

try {
  // 1. Register user & pair device
  const regRes = await fetch(`${baseUrl}/api/auth/register`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      email: 'important_role@cloudora.test',
      password: 'StrongPassword!99',
      displayName: 'Role Isolation User',
    }),
  });
  assert.equal(regRes.status, 201);
  const cookie = regRes.headers.get('set-cookie').split(';')[0];
  const userId = (await regRes.json()).user.id;

  const pairRes = await fetch(`${baseUrl}/api/devices/pair`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ deviceName: 'Test Phone' }),
  });
  assert.equal(pairRes.status, 201);
  const { code } = await pairRes.json();
  const compRes = await fetch(`${baseUrl}/api/devices/complete-pairing`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ code, deviceName: 'Test Phone' }),
  });
  assert.equal(compRes.status, 201);
  const { deviceId } = await compRes.json();

  // 2. Configure Tigris as Primary + 'lru_cache' (priority 1), DBByte as 'important_only' (priority 5)
  assert.equal(
    (
      await fetch(`${baseUrl}/api/cloud/providers/tigris/connect`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Cookie: cookie },
        body: JSON.stringify({
          endpoint: mockS3Url,
          region: 'auto',
          bucket: 'tigris-lru',
          accessKeyId: 't1',
          secretAccessKey: 't2',
          mode: 'lru_cache',
          priority: 1,
          budgetBytes: 8192,
        }),
      })
    ).status,
    200
  );
  assert.equal(
    (
      await fetch(`${baseUrl}/api/delivery/routing/primary`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Cookie: cookie },
        body: JSON.stringify({ primaryProvider: 'tigris' }),
      })
    ).status,
    200
  );
  assert.equal(
    (
      await fetch(`${baseUrl}/api/cloud/providers/dbbyte/connect`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Cookie: cookie },
        body: JSON.stringify({
          endpoint: mockS3Url,
          region: 'auto',
          bucket: 'dbbyte-important',
          accessKeyId: 'd1',
          secretAccessKey: 'd2',
          mode: 'important_only',
          priority: 5,
          budgetBytes: 8192,
        }),
      })
    ).status,
    200
  );

  // Router MUST isolate: 'cache' -> tigris, 'important' -> dbbyte ONLY!
  const cacheTgt = await selectCloudTargetForPurpose({ userId, encryptedSize: 512, purpose: 'cache' });
  assert.equal(cacheTgt.ok, true);
  assert.equal(cacheTgt.providerName, 'tigris');

  const impTgt = await selectCloudTargetForPurpose({ userId, encryptedSize: 512, purpose: 'important' });
  assert.equal(impTgt.ok, true);
  assert.equal(impTgt.providerName, 'dbbyte');

  const stgImp = await selectStagingProvider({
    userId,
    encryptedSize: 512,
    destOnline: true,
    purpose: 'important',
  });
  assert.equal(stgImp.ok, true);
  assert.equal(stgImp.providerName, 'dbbyte');

  // 3. Even if a file is ALREADY cached in Tigris LRU, pinning it Important MUST queue it for DBByte ('important_only')!
  const cacheCol = await col('file_metadata_cache');
  await cacheCol.insertOne({
    id: `${deviceId}:internal:lru_cached_photo_1`,
    user_id: userId,
    device_id: deviceId,
    volume_key: 'internal',
    entry_id: 'lru_cached_photo_1',
    parent_id: 'root',
    relative_path: '.cloudora-vault/lru_cached_photo_1.clde3',
    storage_backend: 'hybrid',
    cloud_cache_provider: 'tigris',
    cloud_cache_key: `cache/${userId}/${deviceId}/lru_cached_photo_1.clde`,
    cloud_cache_size: 512,
    is_dir: false,
    size: 512,
    encryption_version: 'e2ee-v3',
    key_version: 1,
    wrapped_fek: 'wf_1',
    encrypted_meta: 'em_1',
    pinned_important: false,
    cached_at: new Date(),
  });

  const pinRes = await fetch(`${baseUrl}/api/files/lru_cached_photo_1/pin`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ deviceId, volumeKey: 'internal', pinnedImportant: true }),
  });
  assert.equal(pinRes.status, 200);
  const pinJson = await pinRes.json();
  assert.equal(pinJson.pinnedImportant, true);
  assert.equal(pinJson.provider, 'dbbyte');
  assert.equal(pinJson.status, 'queued_for_agent');

  // 4. Dedicated 'important_only' Google Drive account MUST strictly beat priority-1 'lru_cache' Drive account
  await fetch(`${baseUrl}/api/cloud/providers/dbbyte`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: false }),
  });

  const d1Res = await fetch(`${baseUrl}/api/cloud/google-drive/connect-token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({
      email: 'lru_drive@gmail.com',
      label: 'LRU Drive',
      refreshToken: 'ref_1',
      mockAccessToken: 'tok_1',
      mode: 'lru_cache',
      priority: 1,
      limitBytes: 50 * 1024 * 1024,
      reservedScratchBytes: 10 * 1024 * 1024,
      skipVerify: true,
    }),
  });
  const d1Id = (await d1Res.json()).accountId;

  const d2Res = await fetch(`${baseUrl}/api/cloud/google-drive/connect-token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({
      email: 'imp_drive@gmail.com',
      label: 'Important Only Drive',
      refreshToken: 'ref_2',
      mockAccessToken: 'tok_2',
      mode: 'important_only',
      priority: 5,
      limitBytes: 50 * 1024 * 1024,
      reservedScratchBytes: 10 * 1024 * 1024,
      skipVerify: true,
    }),
  });
  const d2Id = (await d2Res.json()).accountId;

  const driveImpPick = await pickDriveAccountForWrite(userId, 512, { purpose: 'important' });
  assert.equal(driveImpPick.ok, true);
  assert.equal(driveImpPick.account.id, d2Id);

  const driveLruPick = await pickDriveAccountForWrite(userId, 512, { purpose: 'cache' });
  assert.equal(driveLruPick.ok, true);
  assert.equal(driveLruPick.account.id, d1Id);

  // 5. If dedicated 'important_only' has insufficient space, MUST NOT spill into 'lru_cache'!
  await fetch(`${baseUrl}/api/cloud/providers/dbbyte`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: true, mode: 'important_only', budgetBytes: 100 }),
  });
  await fetch(`${baseUrl}/api/cloud/google-drive/accounts/${d2Id}`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: false }),
  });
  const fullImpDeny = await selectCloudTargetForPurpose({ userId, encryptedSize: 512, purpose: 'important' });
  assert.equal(fullImpDeny.ok, false);

  // 6. Fallback to 'lru_cache' only when ZERO 'important_only' providers exist
  await fetch(`${baseUrl}/api/cloud/providers/dbbyte`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: false }),
  });
  const fallbackImp = await selectCloudTargetForPurpose({ userId, encryptedSize: 512, purpose: 'important' });
  assert.equal(fallbackImp.ok, true);
  assert.equal(fallbackImp.providerName, 'tigris');

  // 7. canPickDriveAccountForWrite MUST return false when Drive is important_only for non-important 'cache' (avoids doomed 507 on-demand-stage),
  //    and allow 'staging' Drive fallback when allowStagingFallback = true!
  await fetch(`${baseUrl}/api/cloud/google-drive/accounts/${d1Id}`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: true, mode: 'important_only' }),
  });
  await fetch(`${baseUrl}/api/cloud/google-drive/accounts/${d2Id}`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: false }),
  });
  const canCacheOnImportantOnly = await canPickDriveAccountForWrite(userId, 512, {
    purpose: 'cache',
    allowScratchZone: true,
    allowStagingFallback: true,
  });
  assert.equal(canCacheOnImportantOnly, false);

  await fetch(`${baseUrl}/api/cloud/google-drive/accounts/${d1Id}`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: true, mode: 'staging' }),
  });
  const canCacheOnStagingDrive = await canPickDriveAccountForWrite(userId, 512, {
    purpose: 'cache',
    allowScratchZone: true,
    allowStagingFallback: true,
  });
  assert.equal(canCacheOnStagingDrive, true);

  // 8. Dedicated 'agent_retrieve' role: isolates retrieval to its dedicated Drive and supports LRU capacity recovery when full
  const d3Res = await fetch(`${baseUrl}/api/cloud/google-drive/connect-token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({
      email: 'retrieve_drive@gmail.com',
      label: 'Agent Retrieve Drive',
      refreshToken: 'ref_3',
      mockAccessToken: 'tok_3',
      mode: 'agent_retrieve',
      priority: 8,
      limitBytes: 2048,
      reservedScratchBytes: 0,
      skipVerify: true,
    }),
  });
  assert.equal(d3Res.status, 201);
  const d3Id = (await d3Res.json()).accountId;

  const retrievePick = await pickDriveAccountForWrite(userId, 1024, {
    purpose: 'agent_retrieve',
    allowScratchZone: true,
    allowStagingFallback: true,
  });
  assert.equal(retrievePick.ok, true);
  assert.equal(retrievePick.account.id, d3Id);

  // Fill dedicated agent_retrieve Drive with an unpinned on_agent object (1500B / 2048B limit) -> LRU eviction makes 1600B fit
  await cacheCol.insertOne({
    id: `dev1:internal:ret_lru_1`,
    user_id: userId,
    device_id: 'dev1',
    volume_key: 'internal',
    entry_id: 'ret_lru_1',
    drive_account_id: d3Id,
    drive_file_id: 'gd_ret_1',
    drive_size: 1500,
    size: 1500,
    on_agent: true,
    pinned_important: false,
    drive_last_accessed_at: new Date(Date.now() - 60_000),
  });
  const canFitViaLru = await canPickDriveAccountForWrite(userId, 1600, {
    purpose: 'agent_retrieve',
    allowScratchZone: true,
    allowStagingFallback: true,
  });
  assert.equal(canFitViaLru, true);

  // 9. When agent_retrieve is active and full of ONLY pinned_important items, MUST NOT spill to d1 (staging/lru_cache)!
  await cacheCol.updateOne({ id: 'dev1:internal:ret_lru_1' }, { $set: { pinned_important: true } });
  const noSpillWhenAgentRetrieveActive = await pickDriveAccountForWrite(userId, 1600, {
    purpose: 'agent_retrieve',
    allowScratchZone: true,
    allowStagingFallback: true,
  });
  assert.equal(noSpillWhenAgentRetrieveActive.ok, false);

  // Unpin + test Delete All Data (purge) endpoint on Google Drive account & S3 provider
  await cacheCol.updateOne({ id: 'dev1:internal:ret_lru_1' }, { $set: { pinned_important: false } });
  const purgeDriveRes = await fetch(`${baseUrl}/api/cloud/google-drive/accounts/${d3Id}/purge`, {
    method: 'POST',
    headers: { Cookie: cookie },
  });
  assert.equal(purgeDriveRes.status, 200);
  const purgeDriveJson = await purgeDriveRes.json();
  assert.equal(purgeDriveJson.ok, true);
  assert.equal(purgeDriveJson.deletedCount, 1);

  const purgedDoc = await cacheCol.findOne({ id: 'dev1:internal:ret_lru_1' });
  assert.equal(purgedDoc.drive_file_id, undefined);
  assert.equal(purgedDoc.storage_backend, 'agent');

  const purgeS3Res = await fetch(`${baseUrl}/api/cloud/providers/tigris/purge`, {
    method: 'POST',
    headers: { Cookie: cookie },
  });
  assert.equal(purgeS3Res.status, 200);
  const purgeS3Json = await purgeS3Res.json();
  assert.equal(purgeS3Json.ok, true);

  // 10. 33% capacity LRU clear when agent_retrieve fills up + 1-2 month untouched expiry sweep
  await fetch(`${baseUrl}/api/cloud/google-drive/accounts/${d3Id}`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ limitBytes: 3000, reservedScratchBytes: 0 }),
  });
  const nowMs = Date.now();
  const sampleRetrieveDocs = [
    {
      id: 'dev1:internal:ret_33_1',
      user_id: userId,
      device_id: 'dev1',
      volume_key: 'internal',
      entry_id: 'ret_33_1',
      drive_account_id: d3Id,
      drive_file_id: 'gd_33_1',
      drive_size: 700,
      size: 700,
      on_agent: true,
      pinned_important: false,
      drive_last_accessed_at: new Date(nowMs - 400_000),
    },
    {
      id: 'dev1:internal:ret_33_2',
      user_id: userId,
      device_id: 'dev1',
      volume_key: 'internal',
      entry_id: 'ret_33_2',
      drive_account_id: d3Id,
      drive_file_id: 'gd_33_2',
      drive_size: 700,
      size: 700,
      on_agent: true,
      pinned_important: false,
      drive_last_accessed_at: new Date(nowMs - 300_000),
    },
    {
      id: 'dev1:internal:ret_33_3',
      user_id: userId,
      device_id: 'dev1',
      volume_key: 'internal',
      entry_id: 'ret_33_3',
      drive_account_id: d3Id,
      drive_file_id: 'gd_33_3',
      drive_size: 700,
      size: 700,
      on_agent: true,
      pinned_important: false,
      drive_last_accessed_at: new Date(nowMs - 200_000),
    },
    {
      id: 'dev1:internal:ret_33_4',
      user_id: userId,
      device_id: 'dev1',
      volume_key: 'internal',
      entry_id: 'ret_33_4',
      drive_account_id: d3Id,
      drive_file_id: 'gd_33_4',
      drive_size: 700,
      size: 700,
      on_agent: true,
      pinned_important: false,
      drive_last_accessed_at: new Date(nowMs - 100_000),
    },
  ];
  for (const doc of sampleRetrieveDocs) {
    await cacheCol.insertOne(doc);
  }

  // Need 400B while 200B free (deficit=200B), but 33% of 3000B = 990B -> MUST clear 2 oldest items (1400B)
  const pctPick = await pickDriveAccountForWrite(userId, 400, {
    purpose: 'agent_retrieve',
    allowScratchZone: true,
  });
  assert.equal(pctPick.ok, true);
  assert.equal(pctPick.evictedCount, 2);
  assert.equal(pctPick.freedBytes, 1400);

  // Make ret_33_3 stale (65 days untouched) vs ret_33_4 recent (5 days) -> pruneUntouchedAgentRetrieveCache clears only ret_33_3
  await cacheCol.updateOne(
    { id: 'dev1:internal:ret_33_3' },
    { $set: { drive_last_accessed_at: new Date(nowMs - 65 * 24 * 60 * 60 * 1000) } }
  );
  await cacheCol.updateOne(
    { id: 'dev1:internal:ret_33_4' },
    { $set: { drive_last_accessed_at: new Date(nowMs - 5 * 24 * 60 * 60 * 1000) } }
  );
  const ttlRes = await pruneUntouchedAgentRetrieveCache(45 * 24 * 60 * 60 * 1000);
  assert.equal(ttlRes.deletedCount, 1);
  const staleDoc = await cacheCol.findOne({ id: 'dev1:internal:ret_33_3' });
  const freshDoc = await cacheCol.findOne({ id: 'dev1:internal:ret_33_4' });
  assert.equal(staleDoc.drive_file_id, undefined);
  assert.equal(freshDoc.drive_file_id, 'gd_33_4');

  // 11. S3 provider assigned to 'agent_retrieve' is selected per user settings + flow logs two-way read & clear
  await fetch(`${baseUrl}/api/cloud/google-drive/accounts/${d3Id}`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: false }),
  });
  await fetch(`${baseUrl}/api/cloud/providers/tigris`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ enabled: true, mode: 'agent_retrieve', priority: 1 }),
  });
  const s3RetrieveCheck = await canStageAgentRetrieve(userId, 512, { isImportant: false, allowStagingFallback: true });
  assert.equal(s3RetrieveCheck.ok, true);
  assert.equal(s3RetrieveCheck.providerName, 'tigris');
  assert.equal(s3RetrieveCheck.role, 'agent_retrieve');

  const s3RetrievePick = await selectAgentRetrieveTarget({ userId, encryptedSize: 512, isImportant: false });
  assert.equal(s3RetrievePick.ok, true);
  assert.equal(s3RetrievePick.providerName, 'tigris');
  assert.equal(s3RetrievePick.role, 'agent_retrieve');

  await recordFlowLog({
    userId,
    direction: 'agent_to_cloud',
    stage: 'on_demand_retrieve',
    provider: 'tigris',
    accountLabel: 'Tigris',
    role: 'agent_retrieve',
    deviceId: 'dev1',
    fileId: 'ret_flow_test',
    sizeBytes: 512,
    status: 'ok',
    detail: 'Agent -> Tigris',
  });
  await recordFlowLog({
    userId,
    direction: 'cloud_to_client',
    stage: 'cache_hit',
    provider: 'tigris',
    accountLabel: 'Tigris',
    role: 'agent_retrieve',
    deviceId: 'dev1',
    fileId: 'ret_flow_test',
    sizeBytes: 512,
    status: 'ok',
    detail: 'Tigris -> Client',
  });

  const logsGet = await fetch(`${baseUrl}/api/cloud/flow-logs`, { headers: { Cookie: cookie } });
  assert.equal(logsGet.status, 200);
  const logsJson = await logsGet.json();
  assert.equal(logsJson.logs.length >= 2, true);

  const logsDel = await fetch(`${baseUrl}/api/cloud/flow-logs`, { method: 'DELETE', headers: { Cookie: cookie } });
  assert.equal(logsDel.status, 200);
  const logsAfterClear = await (await fetch(`${baseUrl}/api/cloud/flow-logs`, { headers: { Cookie: cookie } })).json();
  assert.equal(logsAfterClear.logs.length, 0);

  // 15. Deleting a file purges both entryId and legacy-path thumbnails and evicts in-memory thumb cache
  const thumbsCol = await col('file_thumbnails');
  const thumbDelEntryId = 'thumb_del_test_1';
  const thumbDelRelPath = '.cloudora-vault/thumb_del_test_1.clde3';
  await cacheCol.insertOne({
    id: `${deviceId}:internal:${thumbDelEntryId}`,
    user_id: userId,
    device_id: deviceId,
    volume_key: 'internal',
    entry_id: thumbDelEntryId,
    parent_id: 'root',
    relative_path: thumbDelRelPath,
    storage_backend: 'hybrid',
    is_dir: false,
    size: 256,
    encryption_version: 'e2ee-v3',
    key_version: 1,
    wrapped_fek: 'wf_thumb_del',
    encrypted_meta: 'em_thumb_del',
    cached_at: new Date(),
  });
  await thumbsCol.insertOne({
    id: `${deviceId}:internal:${thumbDelEntryId}`,
    device_id: deviceId,
    volume_key: 'internal',
    entry_id: thumbDelEntryId,
    encrypted_thumb: 'cipher_thumb_entry_key',
    updated_at: new Date(),
  });
  await thumbsCol.insertOne({
    id: `${deviceId}:internal:${thumbDelRelPath}`,
    device_id: deviceId,
    volume_key: 'internal',
    entry_id: thumbDelRelPath,
    encrypted_thumb: 'cipher_thumb_legacy_path_key',
    updated_at: new Date(),
  });

  const thumbBeforeDel = await fetch(
    `${baseUrl}/api/files/thumbnail?deviceId=${encodeURIComponent(deviceId)}&volumeKey=internal&entryId=${encodeURIComponent(thumbDelEntryId)}`,
    { headers: { Cookie: cookie } }
  );
  assert.equal(thumbBeforeDel.status, 200);

  const fileDelRes = await fetch(`${baseUrl}/api/files`, {
    method: 'DELETE',
    headers: { 'Content-Type': 'application/json', Cookie: cookie },
    body: JSON.stringify({ deviceId, volumeKey: 'internal', entryId: thumbDelEntryId }),
  });
  assert.equal(fileDelRes.status, 200);

  const remainingThumbCount = await thumbsCol.countDocuments({
    id: { $in: [`${deviceId}:internal:${thumbDelEntryId}`, `${deviceId}:internal:${thumbDelRelPath}`] },
  });
  assert.equal(remainingThumbCount, 0);

  const thumbAfterDel = await fetch(
    `${baseUrl}/api/files/thumbnail?deviceId=${encodeURIComponent(deviceId)}&volumeKey=internal&entryId=${encodeURIComponent(thumbDelEntryId)}`,
    { headers: { Cookie: cookie } }
  );
  assert.equal(thumbAfterDel.status, 404);

  console.log('ALL Dedicated Important & Agent Retrieve Role Routing & Isolation Tests PASSED!');
} catch (err) {
  console.error('important_role_routing.test.js FAILED:', err);
  process.exitCode = 1;
} finally {
  mockS3.close();
  server.closeAllConnections?.();
  await new Promise((resolve) => server.close(resolve));
  process.exit(process.exitCode || 0);
}
