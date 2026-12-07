import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import sodium from 'libsodium-wrappers-sumo';

process.env.USE_INMEMORY_DB = 'true';
process.env.NODE_ENV = 'test';
process.env.SESSION_SECRET = 'test-usb-e2ee-batch-secret-only';

await sodium.ready;

const { createAppServer } = await import('../src/index.js');
const { col } = await import('../src/db/mongo.js');

const { server } = await createAppServer();
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const port = server.address().port;
const baseUrl = `http://127.0.0.1:${port}`;

try {
  // 1. Register user and pair an Agent device
  const regRes = await fetch(`${baseUrl}/api/auth/register`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      email: 'usb-e2ee@cloudora.test',
      password: 'StrongPassword!42',
      displayName: 'USB Tester',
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
  assert.ok(compRes.ok);
  const { deviceId, deviceToken } = await compRes.json();

  // 2. Reject unauthenticated request
  const unauthRes = await fetch(`${baseUrl}/api/files/e2ee/batch`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ deviceId, volumeKey: 'internal', items: [] }),
  });
  assert.equal(unauthRes.status, 401);

  // 3. Reject plaintext relativePath outside .cloudora-vault/
  const badPathRes = await fetch(`${baseUrl}/api/files/e2ee/batch`, {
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
          entryId: 'badfile1',
          parentId: 'root',
          relativePath: 'DCIM/plaintext.jpg',
          encryptionVersion: 'e2ee-v3',
          wrappedFek: 'abc',
          encryptedMeta: 'meta',
        },
      ],
    }),
  });
  assert.equal(badPathRes.status, 400);

  // 4. Register nested opaque folder hierarchy + e2ee-v3 file inside .cloudora-vault/
  const folderEntryId = crypto.createHash('sha256').update('Trip2026').digest('hex');
  const subFolderEntryId = crypto.createHash('sha256').update('Trip2026/Day1').digest('hex');
  const fileEntryId = 'usbFileOpaqueId_1';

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
          isDir: true,
          entryId: folderEntryId,
          parentId: 'root',
          encryptedMeta: 'cipher_folder_trip2026',
          modifiedAt: '2026-12-07T08:00:00.000Z',
        },
        {
          isDir: true,
          entryId: subFolderEntryId,
          parentId: folderEntryId,
          encryptedMeta: 'cipher_folder_day1',
          modifiedAt: '2026-12-07T08:00:00.000Z',
        },
        {
          isDir: false,
          entryId: fileEntryId,
          parentId: subFolderEntryId,
          relativePath: `.cloudora-vault/${fileEntryId}.clde3`,
          encryptionVersion: 'e2ee-v3',
          keyVersion: 1,
          vaultKeyVersion: 2,
          wrappedFek: 'cipher_wrapped_fek',
          keyWrapNonce: 'nonce_123',
          vaultId: 'vault_photos',
          frameSize: 4 * 1024 * 1024,
          chunkSize: 4 * 1024 * 1024,
          integrityHash: 'deadbeef01234567',
          streamHeader: 'hdr_b64',
          encryptedMeta: 'cipher_file_meta',
          size: 4096,
          plainSize: 4000,
          modifiedAt: '2026-12-07T08:01:00.000Z',
        },
      ],
    }),
  });
  assert.equal(batchRes.status, 201);
  const batchJson = await batchRes.json();
  assert.equal(batchJson.ok, true);
  assert.equal(batchJson.registered, 3);

  // 5. Upload encrypted thumbnail using Agent device credentials and fetch as web user
  const thumbPost = await fetch(`${baseUrl}/api/files/thumbnail`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'x-device-id': deviceId,
      'x-device-token': deviceToken,
    },
    body: JSON.stringify({
      deviceId,
      volumeKey: 'internal',
      entryId: fileEntryId,
      encryptedThumb: 'cipher_thumb_payload',
    }),
  });
  assert.equal(thumbPost.status, 201);

  const thumbGet = await fetch(
    `${baseUrl}/api/files/thumbnail?deviceId=${encodeURIComponent(deviceId)}&volumeKey=internal&entryId=${encodeURIComponent(fileEntryId)}`,
    { headers: { Cookie: cookie } }
  );
  assert.equal(thumbGet.status, 200);
  const thumbJson = await thumbGet.json();
  assert.equal(thumbJson.encryptedThumb, 'cipher_thumb_payload');

  // 6. Verify folder tree preservation & zero plaintext in DB
  const cacheCol = await col('file_metadata_cache');
  const dbFile = await cacheCol.findOne({ id: `${deviceId}:internal:${fileEntryId}` });
  assert.ok(dbFile);
  assert.equal(dbFile.relative_path, `.cloudora-vault/${fileEntryId}.clde3`);
  assert.equal(dbFile.name, undefined);
  assert.equal(dbFile.parent_path, undefined);
  assert.equal(dbFile.encryption_version, 'e2ee-v3');
  assert.equal(dbFile.vault_id, 'vault_photos');

  const rootListRes = await fetch(
    `${baseUrl}/api/files/list?deviceId=${encodeURIComponent(deviceId)}&volumeKey=internal&parentId=root`,
    { headers: { Cookie: cookie } }
  );
  assert.equal(rootListRes.status, 200);
  const rootList = await rootListRes.json();
  assert.equal(rootList.entries.length, 1);
  assert.equal(rootList.entries[0].entryId, folderEntryId);
  assert.equal(rootList.entries[0].isDir, true);

  const subListRes = await fetch(
    `${baseUrl}/api/files/list?deviceId=${encodeURIComponent(deviceId)}&volumeKey=internal&parentId=${encodeURIComponent(subFolderEntryId)}`,
    { headers: { Cookie: cookie } }
  );
  assert.equal(subListRes.status, 200);
  const subList = await subListRes.json();
  assert.equal(subList.entries.length, 1);
  assert.equal(subList.entries[0].entryId, fileEntryId);
  assert.equal(subList.entries[0].encryptionVersion, 'e2ee-v3');
  assert.equal(subList.entries[0].vaultId, 'vault_photos');
  assert.equal(subList.entries[0].keyWrapNonce, 'nonce_123');
  assert.equal(subList.entries[0].integrityHash, 'deadbeef01234567');

  console.log('USB E2EE batch registration, folder preservation, thumbnail auth, and zero-knowledge DB checks PASSED.');
} finally {
  await new Promise((resolve) => server.close(resolve));
  process.exit(0);
}
