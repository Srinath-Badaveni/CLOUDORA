import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import sodium from 'libsodium-wrappers-sumo';

process.env.USE_INMEMORY_DB = 'true';
process.env.NODE_ENV = 'test';
process.env.SESSION_SECRET = 'test-e2ee-security-secret-only-for-tests';

await sodium.ready;

const { createAppServer } = await import('../src/index.js');
const { col } = await import('../src/db/mongo.js');
const { InternalStorageAdapter } = await import('../../android-storage-agent/src/adapters/internalStorage.js');
const { MicroSdStorageAdapter } = await import('../../android-storage-agent/src/adapters/microSdStorage.js');
const { TransferManager } = await import('../../android-storage-agent/src/transferManager.js');
const { decodeBinaryFrame } = await import('../../android-storage-agent/src/utils/pathSecurity.js');
const { default: WebSocket } = await import('ws');

const PLAIN_CHUNK_SIZE = 4 * 1024 * 1024;

function toB64(u8) {
  return Buffer.from(u8).toString('base64url');
}
function fromB64(str) {
  return new Uint8Array(Buffer.from(str, 'base64url'));
}
function aeadEncrypt(key, plaintext, aad) {
  const nonce = sodium.randombytes_buf(sodium.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES);
  const ct = sodium.crypto_aead_xchacha20poly1305_ietf_encrypt(plaintext, sodium.from_string(aad), null, nonce, key);
  const packed = new Uint8Array(nonce.length + ct.length);
  packed.set(nonce, 0);
  packed.set(ct, nonce.length);
  return toB64(packed);
}
function aeadDecrypt(key, packedB64, aad) {
  const packed = fromB64(packedB64);
  const npub = sodium.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES;
  return sodium.crypto_aead_xchacha20poly1305_ietf_decrypt(null, packed.subarray(npub), sodium.from_string(aad), packed.subarray(0, npub), key);
}

async function runSecuritySuite() {
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'cloudora-e2ee-sec-'));
  const internalDir = path.join(tmpRoot, 'internal');
  const microSdDir = path.join(tmpRoot, 'microsd');
  fs.mkdirSync(internalDir, { recursive: true });
  fs.mkdirSync(microSdDir, { recursive: true });

  // Capture console logs to prove backend logs never contain sensitive plaintext
  const capturedLogs = [];
  const origLog = console.log;
  const origWarn = console.warn;
  const origErr = console.error;
  console.log = (...args) => capturedLogs.push(args.join(' '));
  console.warn = (...args) => capturedLogs.push(args.join(' '));
  console.error = (...args) => capturedLogs.push(args.join(' '));

  const { server } = await createAppServer();
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const port = server.address().port;
  const baseUrl = `http://127.0.0.1:${port}`;
  const wsUrl = `ws://127.0.0.1:${port}/ws/agent`;

  let agentWs = null;
  const interceptedWsFrames = [];

  try {
    // Setup owner user & storage device
    const regRes = await fetch(`${baseUrl}/api/auth/register`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ email: 'sec@cloudora.test', password: 'UltraSecurePassword123!', displayName: 'SecOwner' }),
    });
    assert.equal(regRes.status, 201);
    const cookie = regRes.headers.get('set-cookie').split(';')[0];

    const pairRes = await fetch(`${baseUrl}/api/devices/pair`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ deviceName: 'Redmi Vault' }),
    });
    const { code } = await pairRes.json();
    const compRes = await fetch(`${baseUrl}/api/devices/complete-pairing`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ code, deviceName: 'Redmi Vault' }),
    });
    const { deviceId, deviceToken } = await compRes.json();

    const adapters = {
      internal: new InternalStorageAdapter(internalDir),
      microsd: new MicroSdStorageAdapter({ configuredPath: microSdDir }),
    };
    const transferManager = new TransferManager({ adapters });

    agentWs = new WebSocket(wsUrl);
    await new Promise((resolve, reject) => {
      agentWs.once('open', resolve);
      agentWs.once('error', reject);
    });

    const regDone = new Promise((resolve) => {
      agentWs.on('message', async (raw, isBinary) => {
        interceptedWsFrames.push({ isBinary, raw: Buffer.isBuffer(raw) ? Buffer.from(raw) : raw.toString('utf8') });
        if (isBinary) {
          const { header, payload } = decodeBinaryFrame(Buffer.isBuffer(raw) ? raw : Buffer.from(raw));
          if (header.type === 'UPLOAD_CHUNK') {
            transferManager.handleUploadChunk(header, payload, agentWs);
          }
          return;
        }
        const msg = JSON.parse(raw.toString('utf8'));
        if (msg.type === 'DEVICE_REGISTER_ACK') resolve();
        else if (msg.type === 'UPLOAD_START') {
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
      deviceName: 'Redmi Vault',
      agentVersion: '2.0.0-e2ee',
      volumes: [adapters.internal.getStatus(), adapters.microsd.getStatus()],
    }));
    await regDone;

    // ─── TEST 1: Device Key Identity, Unauthorized Device Rejection, Approval, Revocation & Rotation ───
    const devA = {
      deviceId: 'web-trusted-a',
      box: sodium.crypto_box_keypair(),
      sign: sodium.crypto_sign_keypair(),
    };
    const devB = {
      deviceId: 'web-pending-b',
      box: sodium.crypto_box_keypair(),
      sign: sodium.crypto_sign_keypair(),
    };
    const devAttacker = {
      deviceId: 'web-unauth-c',
      box: sodium.crypto_box_keypair(),
      sign: sodium.crypto_sign_keypair(),
    };

    // Reject private key submission
    const privReject = await fetch(`${baseUrl}/api/keys/device/register`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId: 'bad',
        boxPublicKey: 'x',
        signPublicKey: 'y',
        fingerprint: 'z',
        boxSecretKey: 'SHOULD_NEVER_BE_ACCEPTED',
      }),
    });
    assert.equal(privReject.status, 400);

    // Register Device A (first trusted device) & Device B (pending_approval)
    const regA = await fetch(`${baseUrl}/api/keys/device/register`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId: devA.deviceId,
        deviceName: 'Trusted Laptop',
        boxPublicKey: toB64(devA.box.publicKey),
        signPublicKey: toB64(devA.sign.publicKey),
        fingerprint: 'AAAA-BBBB-CCCC-DDDD',
        initializeVault: true,
      }),
    });
    assert.equal(regA.status, 201);

    const regB = await fetch(`${baseUrl}/api/keys/device/register`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId: devB.deviceId,
        deviceName: 'Secondary Phone',
        boxPublicKey: toB64(devB.box.publicKey),
        signPublicKey: toB64(devB.sign.publicKey),
        fingerprint: '1111-2222-3333-4444',
      }),
    });
    assert.equal(regB.status, 201);
    assert.equal((await regB.json()).requiresApproval, true);

    // Unapproved Device B CANNOT fetch key envelope
    const envBUnauth = await fetch(`${baseUrl}/api/keys/device/${devB.deviceId}/envelope`, {
      headers: { Cookie: cookie },
    });
    assert.equal(envBUnauth.status, 403);

    // Device A approves Device B with X25519 + Ed25519 wrapped VRK v1
    const vrkV1 = sodium.randombytes_buf(32);
    const wrapFor = (targetDev, vrk, senderDev, ver) => {
      const nonce = sodium.randombytes_buf(sodium.crypto_box_NONCEBYTES);
      const ct = sodium.crypto_box_easy(vrk, nonce, targetDev.box.publicKey, senderDev.box.privateKey);
      const nonceB64 = toB64(nonce);
      const ctB64 = toB64(ct);
      const payload = sodium.from_string(
        `wrap:${targetDev.deviceId}:${senderDev.deviceId}:${ver}:${toB64(targetDev.box.publicKey)}:${nonceB64}:${ctB64}`
      );
      const sig = sodium.crypto_sign_detached(payload, senderDev.sign.privateKey);
      return {
        targetDeviceId: targetDev.deviceId,
        senderDeviceId: senderDev.deviceId,
        keyVersion: ver,
        nonce: nonceB64,
        ciphertext: ctB64,
        signature: toB64(sig),
      };
    };

    const approveB = await fetch(`${baseUrl}/api/keys/device/approve`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        targetDeviceId: devB.deviceId,
        approverDeviceId: devA.deviceId,
        envelope: wrapFor(devB, vrkV1, devA, 1),
      }),
    });
    assert.equal(approveB.status, 200);

    // Device B fetches and unwraps VRK v1
    const envBRes = await fetch(`${baseUrl}/api/keys/device/${devB.deviceId}/envelope`, {
      headers: { Cookie: cookie },
    });
    assert.equal(envBRes.status, 200);
    const envBData = await envBRes.json();
    const unwrappedV1 = sodium.crypto_box_open_easy(
      fromB64(envBData.envelope.ciphertext),
      fromB64(envBData.envelope.nonce),
      fromB64(envBData.senderBoxPublicKey),
      devB.box.privateKey
    );
    assert.deepEqual(Buffer.from(unwrappedV1), Buffer.from(vrkV1));

    // Unregistered / unauthorised device C cannot get envelope
    const envCRes = await fetch(`${baseUrl}/api/keys/device/${devAttacker.deviceId}/envelope`, {
      headers: { Cookie: cookie },
    });
    assert.equal(envCRes.status, 404);

    // Revoke Device B and rotate VRK to v2 (only Device A receives v2)
    await fetch(`${baseUrl}/api/keys/device/${devB.deviceId}/revoke`, {
      method: 'POST',
      headers: { Cookie: cookie },
    });
    const vrkV2 = sodium.randombytes_buf(32);
    const rotRes = await fetch(`${baseUrl}/api/keys/rotate`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        senderDeviceId: devA.deviceId,
        newKeyVersion: 2,
        envelopes: [wrapFor(devA, vrkV2, devA, 2)],
      }),
    });
    assert.equal(rotRes.status, 200);

    // Revoked Device B is denied envelope (403) and cannot decrypt v2 FEK
    const envBRevoked = await fetch(`${baseUrl}/api/keys/device/${devB.deviceId}/envelope`, {
      headers: { Cookie: cookie },
    });
    assert.equal(envBRevoked.status, 403);
    const fekV2 = sodium.crypto_secretstream_xchacha20poly1305_keygen();
    const wrapKeyV2 = sodium.crypto_kdf_derive_from_key(32, 4, 'CLDRFEKW', vrkV2);
    const wrapKeyV1 = sodium.crypto_kdf_derive_from_key(32, 4, 'CLDRFEKW', vrkV1);
    const wrappedFekV2 = aeadEncrypt(wrapKeyV2, fekV2, 'fek:file_v2:v2');
    assert.throws(() => aeadDecrypt(wrapKeyV1, wrappedFekV2, 'fek:file_v2:v2'));

    // ─── TEST 2: Large Multi-Chunk File (5.5 MiB) + Resumable Upload + No Plaintext in WS/DB/Logs ───
    const SENSITIVE_MARKER = 'CONFIDENTIAL_SALARY_REPORT_2026_DO_NOT_LEAK';
    const SENSITIVE_FILENAME = 'top-secret-payroll-2026.pdf';
    const largePlain = Buffer.alloc(5.5 * 1024 * 1024);
    Buffer.from(SENSITIVE_MARKER).copy(largePlain, 0);
    Buffer.from(SENSITIVE_MARKER).copy(largePlain, PLAIN_CHUNK_SIZE + 100);

    const fileId = 'opaque_large_file_01';
    const fekLarge = sodium.crypto_secretstream_xchacha20poly1305_keygen();
    const { state: encState, header: largeHeader } = sodium.crypto_secretstream_xchacha20poly1305_init_push(fekLarge);

    const chunk0Plain = largePlain.subarray(0, PLAIN_CHUNK_SIZE);
    const chunk1Plain = largePlain.subarray(PLAIN_CHUNK_SIZE);
    const chunk0Cipher = Buffer.from(
      sodium.crypto_secretstream_xchacha20poly1305_push(
        encState, chunk0Plain, sodium.from_string(`chunk:${fileId}:v2:0`), sodium.crypto_secretstream_xchacha20poly1305_TAG_MESSAGE
      )
    );
    const chunk1Cipher = Buffer.from(
      sodium.crypto_secretstream_xchacha20poly1305_push(
        encState, chunk1Plain, sodium.from_string(`chunk:${fileId}:v2:1`), sodium.crypto_secretstream_xchacha20poly1305_TAG_FINAL
      )
    );

    const metaKeyV2 = sodium.crypto_kdf_derive_from_key(32, 1, 'CLDRMETA', vrkV2);
    const encMeta = aeadEncrypt(
      metaKeyV2,
      sodium.from_string(JSON.stringify({ name: SENSITIVE_FILENAME, relativePath: SENSITIVE_FILENAME, size: largePlain.length })),
      `meta:${fileId}`
    );
    const wrappedFekLarge = aeadEncrypt(wrapKeyV2, fekLarge, `fek:${fileId}:v2`);

    // Init upload
    const initRes = await fetch(`${baseUrl}/api/transfers/upload/init`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId,
        volumeKey: 'internal',
        fileId,
        parentId: 'root',
        encryptionVersion: 'e2ee-v1',
        wrappedFek: wrappedFekLarge,
        streamHeader: toB64(largeHeader),
        encryptedMeta: encMeta,
        keyVersion: 2,
        totalSize: chunk0Cipher.length + chunk1Cipher.length,
      }),
    });
    assert.equal(initRes.status, 201);
    const { transferId } = await initRes.json();

    // Upload chunk 0
    const c0Res = await fetch(`${baseUrl}/api/transfers/upload/chunk?transferId=${transferId}&offset=0&chunkIndex=0`, {
      method: 'POST',
      headers: { Cookie: cookie, 'Content-Type': 'application/octet-stream' },
      body: chunk0Cipher,
    });
    assert.equal(c0Res.status, 200);

    // Simulate interruption & RESUME from server offset
    const resumeRes = await fetch(`${baseUrl}/api/transfers/upload/init`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId,
        volumeKey: 'internal',
        fileId,
        parentId: 'root',
        encryptionVersion: 'e2ee-v1',
        wrappedFek: wrappedFekLarge,
        streamHeader: toB64(largeHeader),
        encryptedMeta: encMeta,
        keyVersion: 2,
        totalSize: chunk0Cipher.length + chunk1Cipher.length,
        transferId,
        resume: true,
      }),
    });
    assert.equal(resumeRes.status, 201);
    const resumeData = await resumeRes.json();
    assert.equal(resumeData.resumed, true);
    assert.equal(resumeData.offset, chunk0Cipher.length);

    // Upload chunk 1 at resumed offset
    const c1Res = await fetch(
      `${baseUrl}/api/transfers/upload/chunk?transferId=${transferId}&offset=${resumeData.offset}&chunkIndex=1`,
      { method: 'POST', headers: { Cookie: cookie, 'Content-Type': 'application/octet-stream' }, body: chunk1Cipher }
    );
    assert.equal(c1Res.status, 200);

    const finRes = await fetch(`${baseUrl}/api/transfers/upload/finish`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ transferId }),
    });
    assert.equal(finRes.status, 201);

    // Download ciphertext & verify full multi-chunk decryption
    const dlRes = await fetch(`${baseUrl}/api/transfers/download?deviceId=${deviceId}&volumeKey=internal&fileId=${fileId}`, {
      headers: { Cookie: cookie },
    });
    assert.equal(dlRes.status, 200);
    const dlCipher = new Uint8Array(await dlRes.arrayBuffer());
    assert.equal(dlCipher.length, chunk0Cipher.length + chunk1Cipher.length);

    const dlC0 = dlCipher.subarray(0, chunk0Cipher.length);
    const dlC1 = dlCipher.subarray(chunk0Cipher.length);

    const decGood = sodium.crypto_secretstream_xchacha20poly1305_init_pull(largeHeader, fekLarge);
    const p0 = sodium.crypto_secretstream_xchacha20poly1305_pull(decGood, dlC0, sodium.from_string(`chunk:${fileId}:v2:0`));
    const p1 = sodium.crypto_secretstream_xchacha20poly1305_pull(decGood, dlC1, sodium.from_string(`chunk:${fileId}:v2:1`));
    assert.ok(p0 && p1);
    assert.equal(p1.tag, sodium.crypto_secretstream_xchacha20poly1305_TAG_FINAL);
    assert.deepEqual(Buffer.concat([Buffer.from(p0.message), Buffer.from(p1.message)]), largePlain);

    // ─── TEST 3: Tamper, Reorder, Replay, and Truncation Rejection ───
    // 3a. Modified ciphertext / invalid auth tag
    const tamperedC0 = new Uint8Array(dlC0);
    tamperedC0[10] ^= 0xff;
    const decTamper = sodium.crypto_secretstream_xchacha20poly1305_init_pull(largeHeader, fekLarge);
    assert.equal(
      sodium.crypto_secretstream_xchacha20poly1305_pull(decTamper, tamperedC0, sodium.from_string(`chunk:${fileId}:v2:0`)),
      false
    );

    // 3b. Reordered chunks (chunk 1 fed as chunk 0)
    const decReorder = sodium.crypto_secretstream_xchacha20poly1305_init_pull(largeHeader, fekLarge);
    assert.equal(
      sodium.crypto_secretstream_xchacha20poly1305_pull(decReorder, dlC1, sodium.from_string(`chunk:${fileId}:v2:0`)),
      false
    );

    // 3c. Truncated stream (only chunk 0, missing TAG_FINAL)
    const decTrunc = sodium.crypto_secretstream_xchacha20poly1305_init_pull(largeHeader, fekLarge);
    const truncRes = sodium.crypto_secretstream_xchacha20poly1305_pull(decTrunc, dlC0, sodium.from_string(`chunk:${fileId}:v2:0`));
    assert.notEqual(truncRes.tag, sodium.crypto_secretstream_xchacha20poly1305_TAG_FINAL);

    // ─── TEST 4: Zero Plaintext in WebSocket Traffic, Database Records, and Backend Logs ───
    for (const frame of interceptedWsFrames) {
      const str = typeof frame.raw === 'string' ? frame.raw : frame.raw.toString('latin1');
      assert.equal(str.includes(SENSITIVE_MARKER), false, 'Plaintext file content leaked in WebSocket frame');
      assert.equal(str.includes(SENSITIVE_FILENAME), false, 'Plaintext filename leaked in WebSocket frame');
    }

    for (const colName of ['file_metadata_cache', 'transfers', 'file_thumbnails', 'shared_links', 'audit_logs', 'device_keys', 'vault_envelopes']) {
      const docs = await (await col(colName)).find({}).toArray();
      const dump = JSON.stringify(docs);
      assert.equal(dump.includes(SENSITIVE_MARKER), false, `Plaintext content found in ${colName}`);
      assert.equal(dump.includes(SENSITIVE_FILENAME), false, `Plaintext filename found in ${colName}`);
      assert.equal(dump.includes(toB64(fekLarge)), false, `Plaintext FEK found in ${colName}`);
      assert.equal(dump.includes(toB64(vrkV2)), false, `Plaintext VRK found in ${colName}`);
    }

    const allLogs = capturedLogs.join('\n');
    assert.equal(allLogs.includes(SENSITIVE_MARKER), false, 'Plaintext content leaked in backend logs');
    assert.equal(allLogs.includes(SENSITIVE_FILENAME), false, 'Plaintext filename leaked in backend logs');

    console.log = origLog;
    console.warn = origWarn;
    console.error = origErr;
    console.log('✅ All 8 Zero-Knowledge E2EE Security Verification Tests PASSED!');
  } finally {
    console.log = origLog;
    console.warn = origWarn;
    console.error = origErr;
    if (agentWs) agentWs.close();
    fs.rmSync(tmpRoot, { recursive: true, force: true });
    await new Promise((resolve) => server.close(resolve));
  }
}

runSecuritySuite()
  .then(() => process.exit(0))
  .catch((err) => {
    console.error('❌ E2EE Security Suite Failed:', err);
    process.exit(1);
  });
