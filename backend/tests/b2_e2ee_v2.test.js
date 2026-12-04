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

const { createAppServer } = await import('../src/index.js');
const { isB2Configured, presignB2Url } = await import('../src/services/b2Storage.js');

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

    const autoPairRes = await fetch(`${baseUrl}/api/devices/auto-pair`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ deviceName: 'Redmi Unified' }),
    });
    assert.equal(autoPairRes.status, 201);
    const paired = await autoPairRes.json();
    assert.ok(paired.deviceId.startsWith('redmi-'));
    assert.ok(paired.deviceToken.length >= 32);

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

    console.log('✅ All 6 Backblaze B2, e2ee-v2 & Unified Auto-Pair Tests PASSED!');
  } finally {
    await shutdown();
  }
}

runTests().catch((err) => {
  console.error('❌ B2 test failed:', err);
  process.exit(1);
});
