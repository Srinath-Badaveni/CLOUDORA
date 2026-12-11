import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

process.env.USE_INMEMORY_DB = 'true';
process.env.NODE_ENV = 'test';
process.env.SESSION_SECRET = 'test-session-secret-only-for-automated-tests';

const { createAppServer } = await import('../src/index.js');
const { config } = await import('../src/config.js');
const { InternalStorageAdapter } = await import('../../android-storage-agent/src/adapters/internalStorage.js');
const { MicroSdStorageAdapter } = await import('../../android-storage-agent/src/adapters/microSdStorage.js');
const { TransferManager } = await import('../../android-storage-agent/src/transferManager.js');
const { decodeBinaryFrame, UnsafePathError, safeResolveInside } = await import('../../android-storage-agent/src/utils/pathSecurity.js');
const { default: WebSocket } = await import('ws');
const { default: sodium } = await import('libsodium-wrappers-sumo');
await sodium.ready;

async function runTests() {
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'pocketcloud-test-'));
  const internalDir = path.join(tmpRoot, 'internal');
  const microSdDir = path.join(tmpRoot, 'microsd');
  fs.mkdirSync(internalDir, { recursive: true });
  fs.mkdirSync(microSdDir, { recursive: true });

  const { server } = await createAppServer();
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const port = server.address().port;
  const baseUrl = `http://127.0.0.1:${port}`;
  const wsUrl = `ws://127.0.0.1:${port}/ws/agent`;
  const { server: failoverServer } = await createAppServer();
  await new Promise((resolve) => failoverServer.listen(0, '127.0.0.1', resolve));
  const failoverWsUrl = `ws://127.0.0.1:${failoverServer.address().port}/ws/client`;

  let cookie = '';
  let agentWs = null;

  try {
    // 1. Health check
    const healthRes = await fetch(`${baseUrl}/api/health`);
    assert.equal(healthRes.status, 200);
    const health = await healthRes.json();
    assert.equal(health.status, 'ok');

    // 2. Unauthorized check
    const unauthRes = await fetch(`${baseUrl}/api/devices`);
    assert.equal(unauthRes.status, 401);

    // 3. Register owner
    const regRes = await fetch(`${baseUrl}/api/auth/register`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        email: 'owner@pocketcloud.local',
        password: 'SuperSecurePassword123!',
        displayName: 'Srinath',
      }),
    });
    assert.equal(regRes.status, 201);
    cookie = regRes.headers.get('set-cookie').split(';')[0];

    const wsTicketRes = await fetch(`${baseUrl}/api/auth/ws-ticket`, {
      method: 'POST',
      headers: { Cookie: cookie },
    });
    assert.equal(wsTicketRes.status, 200);
    const { ticket } = await wsTicketRes.json();
    assert.equal(typeof ticket, 'string');
    const clientWs = new WebSocket(`${failoverWsUrl}?ticket=${ticket}`);
    await new Promise((resolve, reject) => {
      clientWs.once('open', resolve);
      clientWs.once('error', reject);
    });
    const clientWsClosed = new Promise((resolve) => clientWs.once('close', resolve));
    clientWs.close();
    await clientWsClosed;

    const replayWs = new WebSocket(`${failoverWsUrl}?ticket=${ticket}`);
    const replayStatus = await new Promise((resolve, reject) => {
      replayWs.once('unexpected-response', (_request, response) => resolve(response.statusCode));
      replayWs.once('open', () => {
        replayWs.close();
        reject(new Error('WebSocket ticket was accepted more than once'));
      });
      replayWs.once('error', reject);
    });
    assert.equal(replayStatus, 401);

    // 4. Create pairing code & complete pairing
    const pairRes = await fetch(`${baseUrl}/api/devices/pair`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ deviceName: 'Redmi 9 Power Test' }),
    });
    assert.equal(pairRes.status, 201);
    const { code } = await pairRes.json();
    assert.ok(code.startsWith('PC-'));

    const compRes = await fetch(`${baseUrl}/api/devices/complete-pairing`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ code, deviceName: 'Redmi 9 Power' }),
    });
    assert.equal(compRes.status, 201);
    const { deviceId, deviceToken } = await compRes.json();
    assert.ok(deviceId && deviceToken);

    // 5. Connect simulated Redmi agent with real storage adapters
    const internalAdapter = new InternalStorageAdapter(internalDir);
    const microSdAdapter = new MicroSdStorageAdapter({ configuredPath: microSdDir });
    const adapters = { internal: internalAdapter, microsd: microSdAdapter };
    const transferManager = new TransferManager({ adapters });

    agentWs = new WebSocket(wsUrl);
    await new Promise((resolve, reject) => {
      agentWs.once('open', resolve);
      agentWs.once('error', reject);
    });

    const registeredPromise = new Promise((resolve) => {
      agentWs.on('message', async (raw, isBinary) => {
        if (isBinary) {
          const { header, payload } = decodeBinaryFrame(Buffer.isBuffer(raw) ? raw : Buffer.from(raw));
          if (header.type === 'UPLOAD_CHUNK') {
            transferManager.handleUploadChunk(header, payload, agentWs);
          }
          return;
        }
        const msg = JSON.parse(raw.toString('utf8'));
        if (msg.type === 'DEVICE_REGISTER_ACK') {
          assert.equal(msg.status, 'ok');
          resolve();
        } else if (msg.type === 'LIST_FILES') {
          const result = adapters[msg.volumeKey].listFiles(msg.path || '');
          agentWs.send(JSON.stringify({
            type: 'FILE_LIST_RESULT',
            requestId: msg.requestId,
            deviceId,
            status: 'ok',
            ...result,
            volumeStatus: 'writable',
          }));
        } else if (msg.type === 'CREATE_FOLDER') {
          const created = adapters[msg.volumeKey].createFolder(msg.parentPath || '', msg.name);
          agentWs.send(JSON.stringify({ type: 'CREATE_FOLDER_RESULT', requestId: msg.requestId, status: 'ok', ...created }));
        } else if (msg.type === 'UPLOAD_START') {
          const ack = transferManager.startUpload(msg);
          agentWs.send(JSON.stringify({ type: 'UPLOAD_START_ACK', requestId: msg.requestId, status: 'ok', ...ack }));
        } else if (msg.type === 'UPLOAD_COMPLETE') {
          const done = transferManager.completeUpload(msg.transferId);
          agentWs.send(JSON.stringify({ type: 'UPLOAD_COMPLETE', requestId: msg.requestId, status: 'ok', ...done }));
        } else if (msg.type === 'DOWNLOAD_REQUEST') {
          await transferManager.streamDownload(
            { transferId: msg.transferId, requestId: msg.requestId, deviceId, volumeKey: msg.volumeKey, relPath: msg.path },
            agentWs
          );
        }
      });
    });

    agentWs.send(JSON.stringify({
      type: 'DEVICE_REGISTER',
      requestId: crypto.randomUUID(),
      deviceId,
      deviceToken,
      deviceName: 'Redmi 9 Power',
      agentVersion: '1.0.0',
      volumes: [internalAdapter.getStatus(), microSdAdapter.getStatus()],
    }));
    await registeredPromise;

    // 6. Verify device online & real storage volumes in API
    const devsRes = await fetch(`${baseUrl}/api/devices`, { headers: { Cookie: cookie } });
    const { devices } = await devsRes.json();
    assert.equal(devices.length, 1);
    assert.equal(devices[0].status, 'online');
    assert.equal(devices[0].volumes.length, 2);
    assert.equal(devices[0].volumes[0].writable, true);

    // 7. Create E2EE encrypted folder on microSD metadata
    const folderRes = await fetch(`${baseUrl}/api/files/folder`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId,
        volumeKey: 'microsd',
        parentId: 'root',
        entryId: 'opaque-folder-photos',
        encryptedMeta: 'opaque-cipher-meta-folder',
      }),
    });
    assert.equal(folderRes.status, 201);

    // 8. Verify plaintext upload is REJECTED (never silently falls back)
    const plainRejectRes = await fetch(
      `${baseUrl}/api/transfers/upload?deviceId=${deviceId}&volumeKey=microsd&fileName=secret.txt`,
      {
        method: 'POST',
        headers: { Cookie: cookie, 'Content-Type': 'application/octet-stream' },
        body: Buffer.from('plaintext-secret'),
      }
    );
    assert.equal(plainRejectRes.status, 400);

    // 9. Stream upload an E2EE-encrypted 512 KB file to microSD (.cloudora-vault) and verify opaque ciphertext + SHA-256
    const payloadBuf = crypto.randomBytes(512 * 1024);
    const fek = sodium.crypto_secretstream_xchacha20poly1305_keygen();
    const { state: encState, header } = sodium.crypto_secretstream_xchacha20poly1305_init_push(fek);
    const fileId = 'file_test_512k';
    const cipherBuf = Buffer.from(
      sodium.crypto_secretstream_xchacha20poly1305_push(
        encState,
        payloadBuf,
        sodium.from_string(`chunk:${fileId}:v1:0`),
        sodium.crypto_secretstream_xchacha20poly1305_TAG_FINAL
      )
    );
    const cipherSha = crypto.createHash('sha256').update(cipherBuf).digest('hex');

    const upRes = await fetch(
      `${baseUrl}/api/transfers/upload?deviceId=${deviceId}&volumeKey=microsd&fileId=${fileId}&encryptionVersion=e2ee-v1&wrappedFek=wrappedFekB64&streamHeader=${encodeURIComponent(Buffer.from(header).toString('base64url'))}&encryptedMeta=encMetaB64&sha256=${cipherSha}`,
      {
        method: 'POST',
        headers: { Cookie: cookie, 'Content-Type': 'application/octet-stream' },
        body: cipherBuf,
      }
    );
    const upData = await upRes.json();
    assert.equal(upRes.status, 201, JSON.stringify(upData));
    assert.equal(upData.sha256, cipherSha);
    assert.ok(fs.existsSync(path.join(microSdDir, '.cloudora-vault', `${fileId}.clde`)));

    const relayLimit = config.maxRenderFileRelayBytes;
    config.maxRenderFileRelayBytes = 256 * 1024;
    const oversizedRelayRes = await fetch(
      `${baseUrl}/api/transfers/download?deviceId=${deviceId}&volumeKey=microsd&fileId=${fileId}`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(oversizedRelayRes.status, 409);

    config.maxRenderFileRelayBytes = 0;
    const disabledRelayRes = await fetch(
      `${baseUrl}/api/transfers/download?deviceId=${deviceId}&volumeKey=microsd&fileId=${fileId}`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(disabledRelayRes.status, 409);
    const disabledRangeRes = await fetch(
      `${baseUrl}/api/transfers/range?deviceId=${deviceId}&volumeKey=microsd&fileId=${fileId}&length=1024`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(disabledRangeRes.status, 409);
    config.maxRenderFileRelayBytes = relayLimit;

    // 10. Stream download ciphertext and decrypt + verify exact plaintext SHA-256
    const expectedPlainSha = crypto.createHash('sha256').update(payloadBuf).digest('hex');
    const dlRes = await fetch(
      `${baseUrl}/api/transfers/download?deviceId=${deviceId}&volumeKey=microsd&fileId=${fileId}`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(dlRes.status, 200);
    const dlCipher = new Uint8Array(await dlRes.arrayBuffer());
    const decState = sodium.crypto_secretstream_xchacha20poly1305_init_pull(header, fek);
    const decRes = sodium.crypto_secretstream_xchacha20poly1305_pull(
      decState,
      dlCipher,
      sodium.from_string(`chunk:${fileId}:v1:0`)
    );
    assert.ok(decRes);
    assert.equal(decRes.tag, sodium.crypto_secretstream_xchacha20poly1305_TAG_FINAL);
    const dlSha = crypto.createHash('sha256').update(Buffer.from(decRes.message)).digest('hex');
    assert.equal(dlSha, expectedPlainSha);

    // 11. Path traversal check
    assert.throws(() => safeResolveInside(microSdDir, '../../etc/passwd'), UnsafePathError);
    const travRes = await fetch(`${baseUrl}/api/transfers/download?deviceId=${deviceId}&volumeKey=microsd&path=../secret`, {
      headers: { Cookie: cookie },
    });
    assert.equal(travRes.status, 400);

    // 12. Device revocation
    const revRes = await fetch(`${baseUrl}/api/devices/${deviceId}/revoke`, {
      method: 'POST',
      headers: { Cookie: cookie },
    });
    assert.equal(revRes.status, 200);

    console.log('✅ All PocketCloud Milestone 1–6 integration tests passed!');
  } finally {
    if (agentWs) agentWs.close();
    fs.rmSync(tmpRoot, { recursive: true, force: true });
    // Close server cleanly without exiting process before returning
    await new Promise((resolve) => server.close(resolve));
    await new Promise((resolve) => failoverServer.close(resolve));
  }
}

runTests()
  .then(() => process.exit(0))
  .catch((err) => {
    console.error('❌ Test failed:', err);
    process.exit(1);
  });
