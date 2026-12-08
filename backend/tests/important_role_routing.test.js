import assert from 'node:assert/strict';
import http from 'node:http';

process.env.USE_INMEMORY_DB = 'true';
process.env.NODE_ENV = 'test';
process.env.SESSION_SECRET = 'test-important-role-routing-secret';

const { createAppServer } = await import('../src/index.js');
const { col } = await import('../src/db/mongo.js');
const { selectCloudTargetForPurpose, selectStagingProvider } = await import(
  '../src/services/storage/StorageProviderRouter.js'
);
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

  console.log('ALL Dedicated Important Role Routing & Isolation Tests PASSED!');
} catch (err) {
  console.error('important_role_routing.test.js FAILED:', err);
  process.exitCode = 1;
} finally {
  mockS3.close();
  server.closeAllConnections?.();
  await new Promise((resolve) => server.close(resolve));
  process.exit(process.exitCode || 0);
}
