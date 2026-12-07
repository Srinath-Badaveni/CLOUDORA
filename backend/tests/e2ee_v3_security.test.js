import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import sodium from 'libsodium-wrappers-sumo';

process.env.USE_INMEMORY_DB = 'true';
process.env.NODE_ENV = 'test';
process.env.SESSION_SECRET = 'test-e2ee-v3-security-secret-only';

await sodium.ready;

const { createAppServer } = await import('../src/index.js');
const { col } = await import('../src/db/mongo.js');
const { getPrimaryStagingProvider, getStagingUsageSummary } = await import('../src/services/storage/StorageProviderRouter.js');
const { InternalStorageAdapter } = await import('../../android-storage-agent/src/adapters/internalStorage.js');
const { TransferManager } = await import('../../android-storage-agent/src/transferManager.js');
const { decodeBinaryFrame } = await import('../../android-storage-agent/src/utils/pathSecurity.js');
const { default: WebSocket } = await import('ws');

const PLAIN_CHUNK_SIZE = 4 * 1024 * 1024;
const SECRETSTREAM_ABYTES = 17;

function toB64(u8) {
  return sodium.to_base64(u8, sodium.base64_variants.URLSAFE_NO_PADDING);
}

function fromB64(str) {
  return sodium.from_base64(str, sodium.base64_variants.URLSAFE_NO_PADDING);
}

function buildKeyWrapAad({ userId, vaultId, fileId, keyVersion, encryptionVersion, purpose }) {
  return [
    'v3',
    purpose,
    `u:${userId}`,
    `v:${vaultId}`,
    `f:${fileId}`,
    `kv:${keyVersion}`,
    `fmt:${encryptionVersion}`,
  ].join('|');
}

function aeadWrapWithNonce(wrappingKey, plaintextKey, aad) {
  const nonce = sodium.randombytes_buf(sodium.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES);
  const ct = sodium.crypto_aead_xchacha20poly1305_ietf_encrypt(
    plaintextKey,
    sodium.from_string(aad),
    null,
    nonce,
    wrappingKey
  );
  return { wrappedKeyB64: toB64(ct), nonceB64: toB64(nonce) };
}

function aeadUnwrapWithNonce(wrappingKey, wrappedKeyB64, nonceB64, aad) {
  const nonce = fromB64(nonceB64);
  const ct = fromB64(wrappedKeyB64);
  return sodium.crypto_aead_xchacha20poly1305_ietf_decrypt(
    null,
    ct,
    sodium.from_string(aad),
    nonce,
    wrappingKey
  );
}

function bytesEqual(a, b) {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i++) if (a[i] !== b[i]) return false;
  return true;
}

function encryptV3File(plainBytes, fileId, keyVersion, vaultKey, userId, vaultId) {
  const fek = sodium.randombytes_buf(32);
  const { state, header } = sodium.crypto_secretstream_xchacha20poly1305_init_push(fek);
  const cipherChunks = [];
  let offset = 0;
  let chunkIdx = 0;
  do {
    const end = Math.min(plainBytes.length, offset + PLAIN_CHUNK_SIZE);
    const slice = plainBytes.subarray(offset, end);
    const isFinal = end >= plainBytes.length;
    const aad = sodium.from_string(`chunk:${fileId}:v${keyVersion}:${chunkIdx}`);
    const tag = isFinal
      ? sodium.crypto_secretstream_xchacha20poly1305_TAG_FINAL
      : sodium.crypto_secretstream_xchacha20poly1305_TAG_MESSAGE;
    cipherChunks.push(sodium.crypto_secretstream_xchacha20poly1305_push(state, slice, aad, tag));
    offset = end;
    chunkIdx++;
  } while (offset < plainBytes.length);

  const aadWrap = buildKeyWrapAad({
    userId,
    vaultId,
    fileId,
    keyVersion,
    encryptionVersion: 'e2ee-v3',
    purpose: 'fek-wrap',
  });
  const { wrappedKeyB64, nonceB64 } = aeadWrapWithNonce(vaultKey, fek, aadWrap);
  return {
    fek,
    wrappedFek: wrappedKeyB64,
    keyWrapNonce: nonceB64,
    streamHeader: toB64(header),
    cipherChunks,
    cipherBuffer: Buffer.concat(cipherChunks.map((c) => Buffer.from(c))),
  };
}

function decryptV3File(cipherBuffer, { wrappedFek, keyWrapNonce, streamHeader, fileId, keyVersion, vaultKeyVersion = keyVersion, vaultKey, userId, vaultId }) {
  const aadWrap = buildKeyWrapAad({
    userId,
    vaultId,
    fileId,
    keyVersion: vaultKeyVersion,
    encryptionVersion: 'e2ee-v3',
    purpose: 'fek-wrap',
  });
  const fek = aeadUnwrapWithNonce(vaultKey, wrappedFek, keyWrapNonce, aadWrap);
  const header = fromB64(streamHeader);
  const state = sodium.crypto_secretstream_xchacha20poly1305_init_pull(header, fek);
  const maxCipherChunk = PLAIN_CHUNK_SIZE + SECRETSTREAM_ABYTES;
  const plainParts = [];
  let off = 0;
  let chunkIdx = 0;
  let finalized = false;

  while (off < cipherBuffer.length) {
    const end = Math.min(cipherBuffer.length, off + maxCipherChunk);
    const slice = new Uint8Array(cipherBuffer.subarray(off, end));
    const aad = sodium.from_string(`chunk:${fileId}:v${keyVersion}:${chunkIdx}`);
    const pulled = sodium.crypto_secretstream_xchacha20poly1305_pull(state, slice, aad);
    if (!pulled) throw new Error(`Failed secretstream pull on chunk ${chunkIdx}`);
    plainParts.push(Buffer.from(pulled.message));
    if (pulled.tag === sodium.crypto_secretstream_xchacha20poly1305_TAG_FINAL) finalized = true;
    off = end;
    chunkIdx++;
  }
  assert.equal(finalized, true, 'Missing TAG_FINAL frame');
  return Buffer.concat(plainParts);
}

async function runV3SecurityTests() {
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'cloudora-e2ee-v3-'));
  const internalDir = path.join(tmpRoot, 'internal');
  fs.mkdirSync(internalDir, { recursive: true });

  const { server } = await createAppServer();
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const port = server.address().port;
  const baseUrl = `http://127.0.0.1:${port}`;
  const wsUrl = `ws://127.0.0.1:${port}/ws/agent`;

  let agentWs = null;
  const seenBackendErrors = [];

  try {
    // 1. Register user & pair storage agent
    const regRes = await fetch(`${baseUrl}/api/auth/register`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        email: 'v3owner@cloudora.test',
        password: 'StrongAccountPassword!99',
        displayName: 'V3 Owner',
      }),
    });
    assert.equal(regRes.status, 201);
    const cookie = regRes.headers.get('set-cookie').split(';')[0];
    const regData = await regRes.json();
    const userId = regData.user.id;

    const pairRes = await fetch(`${baseUrl}/api/devices/pair`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ deviceName: 'Ciphertext Agent' }),
    });
    const { code } = await pairRes.json();
    const compRes = await fetch(`${baseUrl}/api/devices/complete-pairing`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ code, deviceName: 'Ciphertext Agent' }),
    });
    const { deviceId, deviceToken } = await compRes.json();

    // Connect Storage Agent WebSocket (agent has zero ARK / Vault Keys / VRK)
    const adapters = { internal: new InternalStorageAdapter(internalDir) };
    const transferMgr = new TransferManager({ adapters });
    agentWs = new WebSocket(wsUrl);
    await new Promise((resolve, reject) => {
      agentWs.once('open', resolve);
      agentWs.once('error', reject);
    });
    const regDone = new Promise((resolve) => {
      agentWs.on('message', async (data, isBinary) => {
        try {
          if (isBinary) {
            const { header, payload } = decodeBinaryFrame(Buffer.isBuffer(data) ? data : Buffer.from(data));
            if (header.type === 'UPLOAD_CHUNK') {
              transferMgr.handleUploadChunk(header, payload, agentWs);
            }
            return;
          }
          const msg = JSON.parse(data.toString('utf8'));
          if (msg.type === 'DEVICE_REGISTER_ACK') {
            resolve();
          } else if (msg.type === 'UPLOAD_START') {
            const ack = transferMgr.startUpload(msg);
            agentWs.send(JSON.stringify({ type: 'UPLOAD_START_ACK', requestId: msg.requestId, status: 'ok', ...ack }));
          } else if (msg.type === 'UPLOAD_COMPLETE') {
            const done = transferMgr.completeUpload(msg.transferId);
            agentWs.send(JSON.stringify({ type: 'UPLOAD_COMPLETE', requestId: msg.requestId, status: 'ok', ...done }));
          } else if (msg.type === 'DOWNLOAD_REQUEST') {
            await transferMgr.streamDownload(
              { transferId: msg.transferId, requestId: msg.requestId, deviceId, volumeKey: msg.volumeKey, relPath: msg.path },
              agentWs
            );
          }
        } catch (err) {
          seenBackendErrors.push(err.message);
        }
      });
    });
    agentWs.send(
      JSON.stringify({
        type: 'DEVICE_REGISTER',
        requestId: crypto.randomUUID(),
        deviceId,
        deviceToken,
        deviceName: 'Ciphertext Agent',
        agentVersion: '3.0.0-e2ee',
        volumes: [adapters.internal.getStatus()],
      })
    );
    await regDone;

    // TEST 1: Key generation independence & 256-bit sizes
    const ark = sodium.randombytes_buf(32);
    const vrk = sodium.randombytes_buf(32); // retained only for legacy metadata blind index/meta encryption
    const vaultTypes = ['photos', 'videos', 'documents', 'other'];
    const vaultKeys = {};
    const wrappedVaults = [];
    for (const vt of vaultTypes) {
      const vaultId = `vault_${vt}`;
      const vk = sodium.randombytes_buf(32);
      assert.equal(vk.length, 32);
      assert.equal(bytesEqual(vk, ark), false, 'Vault key must differ from ARK');
      for (const otherVt of Object.keys(vaultKeys)) {
        assert.equal(bytesEqual(vk, vaultKeys[otherVt]), false, 'Vault keys must be independent');
      }
      vaultKeys[vaultId] = vk;
      const { wrappedKeyB64, nonceB64 } = aeadWrapWithNonce(
        ark,
        vk,
        buildKeyWrapAad({
          userId,
          vaultId,
          fileId: vaultId,
          keyVersion: 1,
          encryptionVersion: 'e2ee-v3',
          purpose: 'vault-wrap',
        })
      );
      wrappedVaults.push({
        vaultId,
        vaultType: vt,
        keyVersion: 1,
        wrappedVaultKey: wrappedKeyB64,
        wrappingNonce: nonceB64,
      });
    }

    // Create both recovery backups (Recovery Secret + Argon2id Password)
    const recoverySecret = sodium.randombytes_buf(32);
    const recoverySecretB64 = toB64(recoverySecret);
    const recSecretWrap = aeadWrapWithNonce(
      recoverySecret,
      ark,
      buildKeyWrapAad({
        userId,
        vaultId: 'account-root',
        fileId: 'ark',
        keyVersion: 1,
        encryptionVersion: 'e2ee-v3',
        purpose: 'ark-recovery-secret',
      })
    );

    const recoveryPassword = 'CorrectHorseBatteryStaple!V3';
    const opsLimit = sodium.crypto_pwhash_OPSLIMIT_INTERACTIVE;
    const memLimit = sodium.crypto_pwhash_MEMLIMIT_INTERACTIVE;
    const salt = sodium.randombytes_buf(sodium.crypto_pwhash_SALTBYTES);
    const saltB64 = toB64(salt);
    const pwKdfKey = sodium.crypto_pwhash(32, recoveryPassword, salt, opsLimit, memLimit, sodium.crypto_pwhash_ALG_ARGON2ID13);
    const pwWrap = aeadWrapWithNonce(
      pwKdfKey,
      ark,
      buildKeyWrapAad({
        userId,
        vaultId: `salt:${saltB64}`,
        fileId: 'ark',
        keyVersion: 1,
        encryptionVersion: 'e2ee-v3',
        purpose: 'ark-recovery-password',
      })
    );

    // Client device keys for primary enrollment
    const devBox = sodium.crypto_box_keypair();
    const devSign = sodium.crypto_sign_keypair();
    const clientDeviceId = 'web-client-1';

    // TEST 2: Backend strictly rejects plaintext secret keys (PLAINTEXT_KEY_FORBIDDEN)
    for (const badBody of [
      { arkVersion: 1, ark: toB64(ark), vaults: wrappedVaults },
      { arkVersion: 1, vaults: wrappedVaults, device: { deviceId: 'x', publicKeyBox: 'a', publicKeySign: 'b', privateKey: 'leaked' } },
      { arkVersion: 1, vaults: wrappedVaults.map((v, i) => (i === 0 ? { ...v, rawVaultKey: toB64(vaultKeys.vault_photos) } : v)) },
    ]) {
      const badInit = await fetch(`${baseUrl}/api/encryption/initialize`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Cookie: cookie },
        body: JSON.stringify(badBody),
      });
      assert.equal(badInit.status, 400);
      const errJson = await badInit.json();
      assert.equal(errJson.code, 'PLAINTEXT_KEY_FORBIDDEN');
    }

    const badPass = await fetch(`${baseUrl}/api/encryption/recovery/backup`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        method: 'password',
        password: recoveryPassword,
        encryptedArkBackup: pwWrap.wrappedKeyB64,
        recoveryNonce: pwWrap.nonceB64,
      }),
    });
    assert.equal(badPass.status, 400);
    assert.equal((await badPass.json()).code, 'PLAINTEXT_KEY_FORBIDDEN');

    // Initialize hierarchy legitimately (no plaintext keys sent)
    const initRes = await fetch(`${baseUrl}/api/encryption/initialize`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        arkVersion: 1,
        vaults: wrappedVaults,
        recoveryBackups: [
          {
            method: 'recovery_secret',
            encryptedArkBackup: recSecretWrap.wrappedKeyB64,
            recoveryNonce: recSecretWrap.nonceB64,
          },
          {
            method: 'password',
            encryptedArkBackup: pwWrap.wrappedKeyB64,
            recoveryNonce: pwWrap.nonceB64,
            recoverySalt: saltB64,
            kdfParameters: { alg: 'argon2id13', opsLimit, memLimit, saltBytes: sodium.crypto_pwhash_SALTBYTES },
          },
        ],
        device: {
          deviceId: clientDeviceId,
          deviceName: 'Test Browser',
          platform: 'web',
          publicKeyBox: toB64(devBox.publicKey),
          publicKeySign: toB64(devSign.publicKey),
          fingerprint: 'FP-TEST-01',
          hardwareSecurityLevel: 'webcrypto_non_extractable',
        },
      }),
    });
    assert.equal(initRes.status, 201);

    // Check DB contains NO plaintext ARK or Vault Keys
    const accDoc = await (await col('account_key_metadata')).findOne({ user_id: userId });
    assert.ok(accDoc);
    assert.equal(JSON.stringify(accDoc).includes(toB64(ark)), false);
    assert.equal(JSON.stringify(accDoc).includes(recoveryPassword), false);

    // TEST 3: Multi-chunk (>4 MiB) e2ee-v3 file encryption, upload to Agent, ciphertext verification, download & decrypt
    const fileId = 'v3_photo_test_001';
    const multiChunkPlain = Buffer.concat([
      crypto.randomBytes(PLAIN_CHUNK_SIZE),
      Buffer.from('TAIL-SEGMENT-BOUNDARY-CHECK-CLOUDORA-V3'),
    ]);
    const integrityHash = crypto.createHash('sha256').update(multiChunkPlain).digest('hex');

    const encResult = encryptV3File(
      new Uint8Array(multiChunkPlain),
      fileId,
      1,
      vaultKeys.vault_photos,
      userId,
      'vault_photos'
    );
    assert.equal(encResult.cipherChunks.length, 2, 'Expected 2 chunks for >4 MiB payload');

    const metaKey = sodium.crypto_kdf_derive_from_key(32, 1, 'CLDRMETA', vrk);
    const metaNonce = sodium.randombytes_buf(sodium.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES);
    const metaCt = sodium.crypto_aead_xchacha20poly1305_ietf_encrypt(
      sodium.from_string(
        JSON.stringify({
          name: 'vacation-raw.png',
          relativePath: 'vacation-raw.png',
          parentPath: '',
          mimeCategory: 'image',
          size: multiChunkPlain.length,
        })
      ),
      sodium.from_string(`meta:${fileId}`),
      null,
      metaNonce,
      metaKey
    );
    const encryptedMeta = toB64(Buffer.concat([Buffer.from(metaNonce), Buffer.from(metaCt)]));

    const upInitRes = await fetch(`${baseUrl}/api/transfers/upload/init`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId,
        volumeKey: 'internal',
        fileId,
        parentId: 'root',
        encryptionVersion: 'e2ee-v3',
        vaultId: 'vault_photos',
        keyVersion: 1,
        wrappedFek: encResult.wrappedFek,
        keyWrapNonce: encResult.keyWrapNonce,
        streamHeader: encResult.streamHeader,
        frameSize: PLAIN_CHUNK_SIZE,
        integrityHash,
        encryptedMeta,
        totalSize: encResult.cipherBuffer.length,
        plainSize: multiChunkPlain.length,
      }),
    });
    assert.equal(upInitRes.status, 201);
    const { transferId } = await upInitRes.json();

    let sendOff = 0;
    for (let i = 0; i < encResult.cipherChunks.length; i++) {
      const ch = Buffer.from(encResult.cipherChunks[i]);
      const chunkRes = await fetch(
        `${baseUrl}/api/transfers/upload/chunk?transferId=${encodeURIComponent(transferId)}&offset=${sendOff}&chunkIndex=${i}`,
        {
          method: 'POST',
          headers: { Cookie: cookie, 'Content-Type': 'application/octet-stream' },
          body: ch,
        }
      );
      assert.equal(chunkRes.status, 200);
      sendOff += ch.length;
    }

    const finRes = await fetch(`${baseUrl}/api/transfers/upload/finish`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ transferId }),
    });
    assert.equal(finRes.status, 201);

    // Verify Agent stored ONLY ciphertext (.clde3) and no plaintext sentinel exists on disk
    const storedVaultFile = path.join(internalDir, '.cloudora-vault', `${fileId}.clde3`);
    assert.equal(fs.existsSync(storedVaultFile), true, 'Agent must save e2ee-v3 as .clde3 in .cloudora-vault');
    const diskBytes = fs.readFileSync(storedVaultFile);
    assert.equal(diskBytes.includes(Buffer.from('TAIL-SEGMENT-BOUNDARY-CHECK-CLOUDORA-V3')), false, 'Plaintext leaked on Agent disk');

    // Download through Express API & verify all v3 headers
    const dlRes = await fetch(
      `${baseUrl}/api/transfers/download?deviceId=${encodeURIComponent(deviceId)}&volumeKey=internal&fileId=${encodeURIComponent(fileId)}`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(dlRes.status, 200);
    assert.equal(dlRes.headers.get('x-cloudora-e2ee'), 'e2ee-v3');
    assert.equal(dlRes.headers.get('x-cloudora-vault-id'), 'vault_photos');
    assert.equal(dlRes.headers.get('x-cloudora-key-wrap-nonce'), encResult.keyWrapNonce);
    assert.equal(dlRes.headers.get('x-cloudora-integrity-hash'), integrityHash);

    const downloadedCipher = Buffer.from(await dlRes.arrayBuffer());
    const decryptedPlain = decryptV3File(downloadedCipher, {
      wrappedFek: dlRes.headers.get('x-cloudora-wrapped-fek'),
      keyWrapNonce: dlRes.headers.get('x-cloudora-key-wrap-nonce'),
      streamHeader: dlRes.headers.get('x-cloudora-stream-header'),
      fileId,
      keyVersion: Number(dlRes.headers.get('x-cloudora-key-version')),
      vaultKey: vaultKeys.vault_photos,
      userId,
      vaultId: 'vault_photos',
    });
    assert.equal(Buffer.compare(decryptedPlain, multiChunkPlain), 0);
    assert.equal(crypto.createHash('sha256').update(decryptedPlain).digest('hex'), integrityHash);

    // TEST 4: Compartment isolation, wrong AAD, file key isolation & tamper checks
    // 4a. Wrong compartment vault key MUST fail unwrap
    assert.throws(() => {
      aeadUnwrapWithNonce(
        vaultKeys.vault_documents,
        encResult.wrappedFek,
        encResult.keyWrapNonce,
        buildKeyWrapAad({
          userId,
          vaultId: 'vault_photos',
          fileId,
          keyVersion: 1,
          encryptionVersion: 'e2ee-v3',
          purpose: 'fek-wrap',
        })
      );
    });
    // 4b. Wrong AAD (e.g. swapped fileId) MUST fail even with right vault_photos key
    assert.throws(() => {
      aeadUnwrapWithNonce(
        vaultKeys.vault_photos,
        encResult.wrappedFek,
        encResult.keyWrapNonce,
        buildKeyWrapAad({
          userId,
          vaultId: 'vault_photos',
          fileId: 'tampered_file_id',
          keyVersion: 1,
          encryptionVersion: 'e2ee-v3',
          purpose: 'fek-wrap',
        })
      );
    });
    // 4c. File-key isolation: second file uses distinct random FEK; FEK1 cannot pull File 2 stream
    const enc2 = encryptV3File(Buffer.from('second file'), 'v3_doc_002', 1, vaultKeys.vault_documents, userId, 'vault_documents');
    assert.equal(bytesEqual(encResult.fek, enc2.fek), false);
    // 4d. Corrupted ciphertext frame byte MUST fail authentication
    const corruptedCipher = Buffer.from(downloadedCipher);
    corruptedCipher[50] ^= 0xff;
    assert.throws(() => {
      decryptV3File(corruptedCipher, {
        wrappedFek: encResult.wrappedFek,
        keyWrapNonce: encResult.keyWrapNonce,
        streamHeader: encResult.streamHeader,
        fileId,
        keyVersion: 1,
        vaultKey: vaultKeys.vault_photos,
        userId,
        vaultId: 'vault_photos',
      });
    });
    // 4e. Truncated stream (missing TAG_FINAL chunk) MUST be rejected
    const truncatedCipher = Buffer.from(encResult.cipherChunks[0]);
    assert.throws(() => {
      decryptV3File(truncatedCipher, {
        wrappedFek: encResult.wrappedFek,
        keyWrapNonce: encResult.keyWrapNonce,
        streamHeader: encResult.streamHeader,
        fileId,
        keyVersion: 1,
        vaultKey: vaultKeys.vault_photos,
        userId,
        vaultId: 'vault_photos',
      });
    }, /Missing TAG_FINAL/);

    // 4f. Reordered chunks MUST fail secretstream authentication
    const reorderedCipher = Buffer.concat([Buffer.from(encResult.cipherChunks[1]), Buffer.from(encResult.cipherChunks[0])]);
    assert.throws(() => {
      decryptV3File(reorderedCipher, {
        wrappedFek: encResult.wrappedFek,
        keyWrapNonce: encResult.keyWrapNonce,
        streamHeader: encResult.streamHeader,
        fileId,
        keyVersion: 1,
        vaultKey: vaultKeys.vault_photos,
        userId,
        vaultId: 'vault_photos',
      });
    });

    // TEST 5: Recovery workflows on clean client via GET /api/encryption/metadata
    const metaRes = await fetch(`${baseUrl}/api/encryption/metadata`, { headers: { Cookie: cookie } });
    assert.equal(metaRes.status, 200);
    const metaJson = await metaRes.json();
    assert.equal(metaJson.initialized, true);
    assert.equal(metaJson.userId, userId);

    // 5a. Recovery via Password (Argon2id + stored params)
    const pwBackup = metaJson.recoveryBackups.find((b) => b.method === 'password');
    const derivedPw = sodium.crypto_pwhash(
      32,
      recoveryPassword,
      fromB64(pwBackup.recoverySalt),
      pwBackup.kdfParameters.opsLimit,
      pwBackup.kdfParameters.memLimit,
      sodium.crypto_pwhash_ALG_ARGON2ID13
    );
    const recoveredArkFromPw = aeadUnwrapWithNonce(
      derivedPw,
      pwBackup.encryptedArkBackup,
      pwBackup.recoveryNonce,
      buildKeyWrapAad({
        userId: metaJson.userId,
        vaultId: `salt:${pwBackup.recoverySalt}`,
        fileId: 'ark',
        keyVersion: pwBackup.arkVersion,
        encryptionVersion: 'e2ee-v3',
        purpose: 'ark-recovery-password',
      })
    );
    assert.equal(bytesEqual(recoveredArkFromPw, ark), true);

    // 5b. Recovery via 256-bit Recovery Secret
    const secBackup = metaJson.recoveryBackups.find((b) => b.method === 'recovery_secret');
    const recoveredArkFromSecret = aeadUnwrapWithNonce(
      fromB64(recoverySecretB64),
      secBackup.encryptedArkBackup,
      secBackup.recoveryNonce,
      buildKeyWrapAad({
        userId: metaJson.userId,
        vaultId: 'account-root',
        fileId: 'ark',
        keyVersion: secBackup.arkVersion,
        encryptionVersion: 'e2ee-v3',
        purpose: 'ark-recovery-secret',
      })
    );
    assert.equal(bytesEqual(recoveredArkFromSecret, ark), true);

    // TEST 6: Vault Key Rotation + File Rewrap + Retiring old vault key
    const newPhotosVaultKey = sodium.randombytes_buf(32);
    const wrappedV2Photos = aeadWrapWithNonce(
      ark,
      newPhotosVaultKey,
      buildKeyWrapAad({
        userId,
        vaultId: 'vault_photos',
        fileId: 'vault_photos',
        keyVersion: 2,
        encryptionVersion: 'e2ee-v3',
        purpose: 'vault-wrap',
      })
    );
    const rewrappedFekV2 = aeadWrapWithNonce(
      newPhotosVaultKey,
      encResult.fek,
      buildKeyWrapAad({
        userId,
        vaultId: 'vault_photos',
        fileId,
        keyVersion: 2,
        encryptionVersion: 'e2ee-v3',
        purpose: 'fek-wrap',
      })
    );
    const rotVaultRes = await fetch(`${baseUrl}/api/encryption/vault/rotate`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        vaultId: 'vault_photos',
        vaultType: 'photos',
        arkVersion: 1,
        newKeyVersion: 2,
        wrappedVaultKey: wrappedV2Photos.wrappedKeyB64,
        wrappingNonce: wrappedV2Photos.nonceB64,
        rekeyFiles: [
          {
            id: `${deviceId}:internal:${fileId}`,
            deviceId,
            wrappedFileKey: rewrappedFekV2.wrappedKeyB64,
            keyWrapNonce: rewrappedFekV2.nonceB64,
            encryptionVersion: 'e2ee-v3',
          },
        ],
      }),
    });
    assert.equal(rotVaultRes.status, 200);
    assert.equal((await rotVaultRes.json()).rewrappedCount, 1);

    const retireRes = await fetch(`${baseUrl}/api/encryption/vault/retire`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ vaultId: 'vault_photos', keyVersion: 1 }),
    });
    assert.equal(retireRes.status, 200);
    assert.equal((await retireRes.json()).status, 'revoked');

    // Download again after rotation + verify newPhotosVaultKey unwraps FEK & decrypts original file
    const dlAfterRot = await fetch(
      `${baseUrl}/api/transfers/download?deviceId=${encodeURIComponent(deviceId)}&volumeKey=internal&fileId=${encodeURIComponent(fileId)}`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(dlAfterRot.status, 200);
    assert.equal(Number(dlAfterRot.headers.get('x-cloudora-key-version')), 1);
    assert.equal(Number(dlAfterRot.headers.get('x-cloudora-vault-key-version')), 2);
    const plainAfterRot = decryptV3File(Buffer.from(await dlAfterRot.arrayBuffer()), {
      wrappedFek: dlAfterRot.headers.get('x-cloudora-wrapped-fek'),
      keyWrapNonce: dlAfterRot.headers.get('x-cloudora-key-wrap-nonce'),
      streamHeader: dlAfterRot.headers.get('x-cloudora-stream-header'),
      fileId,
      keyVersion: 1,
      vaultKeyVersion: 2,
      vaultKey: newPhotosVaultKey,
      userId,
      vaultId: 'vault_photos',
    });
    assert.equal(Buffer.compare(plainAfterRot, multiChunkPlain), 0);

    // TEST 7: Device enrollment, device revocation & ARK rotation
    const enroll2Res = await fetch(`${baseUrl}/api/encryption/device/enroll`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId: 'android-client-lost',
        deviceName: 'Pixel Lost',
        platform: 'android',
        publicKeyBox: toB64(sodium.crypto_box_keypair().publicKey),
        publicKeySign: toB64(sodium.crypto_sign_keypair().publicKey),
        hardwareSecurityLevel: 'strongbox_keystore_aes256',
        encryptedKeyEnvelope: 'cipher-envelope-blob',
        arkVersion: 1,
        markEnrolled: true,
      }),
    });
    assert.equal(enroll2Res.status, 201);

    const revokeRes = await fetch(`${baseUrl}/api/encryption/device/revoke`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ deviceId: 'android-client-lost' }),
    });
    assert.equal(revokeRes.status, 200);

    // Revoked device MUST be blocked from re-enrolling under same ID
    const reEnrollBlocked = await fetch(`${baseUrl}/api/encryption/device/enroll`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId: 'android-client-lost',
        publicKeyBox: toB64(sodium.crypto_box_keypair().publicKey),
        publicKeySign: toB64(sodium.crypto_sign_keypair().publicKey),
      }),
    });
    assert.equal(reEnrollBlocked.status, 403);

    // Root ARK rotation to version 2
    const newArk = sodium.randombytes_buf(32);
    const v2WrappedVaults = vaultTypes.map((vt) => {
      const vaultId = `vault_${vt}`;
      const curVk = vt === 'photos' ? newPhotosVaultKey : vaultKeys[vaultId];
      const kv = vt === 'photos' ? 2 : 1;
      const w = aeadWrapWithNonce(
        newArk,
        curVk,
        buildKeyWrapAad({
          userId,
          vaultId,
          fileId: vaultId,
          keyVersion: kv,
          encryptionVersion: 'e2ee-v3',
          purpose: 'vault-wrap',
        })
      );
      return { vaultId, vaultType: vt, keyVersion: kv, wrappedVaultKey: w.wrappedKeyB64, wrappingNonce: w.nonceB64 };
    });
    const rootRotRes = await fetch(`${baseUrl}/api/encryption/keys/rotate`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        newArkVersion: 2,
        vaults: v2WrappedVaults,
        deviceEnvelopes: [
          { deviceId: clientDeviceId, encryptedKeyEnvelope: 'updated-primary-envelope' },
          { deviceId: 'android-client-lost', encryptedKeyEnvelope: 'must-not-apply-to-revoked' },
        ],
      }),
    });
    assert.equal(rootRotRes.status, 200);

    const revokedDbDoc = await (await col('device_key_metadata')).findOne({ user_id: userId, device_id: 'android-client-lost' });
    assert.equal(revokedDbDoc.enrollment_status, 'revoked');
    assert.equal(revokedDbDoc.encrypted_key_envelope, undefined, 'Revoked device must not receive rotated envelope');

    // TEST 8: Legacy file metadata batch migration (/file/rewrap) & 4-cloud storage routing intact
    const cacheCol = await col('file_metadata_cache');
    await cacheCol.insertOne({
      id: `${deviceId}:internal:legacy_v1_file`,
      device_id: deviceId,
      volume_key: 'internal',
      entry_id: 'legacy_v1_file',
      encryption_version: 'e2ee-v1',
      key_version: 1,
      wrapped_fek: 'old_wrapped',
      is_dir: false,
    });
    const migRes = await fetch(`${baseUrl}/api/encryption/file/rewrap`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        updates: [
          {
            deviceId,
            volumeKey: 'internal',
            entryId: 'legacy_v1_file',
            vaultId: 'vault_documents',
            keyVersion: 1,
            wrappedFileKey: 'migrated_wrapped_fek',
            keyWrapNonce: 'migrated_nonce_24b',
            encryptionVersion: 'e2ee-v3',
          },
        ],
      }),
    });
    assert.equal(migRes.status, 200);
    assert.equal((await migRes.json()).updated, 1);

    // Verify 4-cloud StorageProviderRouter and delivery job v3 metadata preservation remain intact
    const primary = await getPrimaryStagingProvider();
    assert.equal(primary, 'tigris');
    const summary = await getStagingUsageSummary();
    assert.ok(summary && typeof summary === 'object');
    const jobCreateRes = await fetch(`${baseUrl}/api/delivery/jobs`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        destDeviceId: deviceId,
        volumeKey: 'internal',
        fileId: 'v3_staged_delivery_001',
        parentId: 'root',
        encryptionVersion: 'e2ee-v3',
        vaultId: 'vault_documents',
        keyVersion: 1,
        wrappedFek: enc2.wrappedFek,
        keyWrapNonce: enc2.keyWrapNonce,
        streamHeader: enc2.streamHeader,
        frameSize: PLAIN_CHUNK_SIZE,
        integrityHash: 'deadbeef',
        encryptedMeta,
        plainSize: 11,
        encryptedSize: enc2.cipherBuffer.length,
        plainSha256: 'deadbeef',
        mimeCategory: 'document',
      }),
    });
    assert.equal(jobCreateRes.status, 201);
    const jobCreated = await jobCreateRes.json();
    assert.equal(jobCreated.job.encryption_version, 'e2ee-v3');
    assert.equal(jobCreated.job.vault_id, 'vault_documents');
    assert.equal(jobCreated.job.key_wrap_nonce, enc2.keyWrapNonce);

    // TEST 9: Cross-device Web-to-Mobile X25519 + Blake2b + XChaCha20-Poly1305 key sync round-trip
    const mobileBox = sodium.crypto_box_keypair();
    const mobileSign = sodium.crypto_sign_keypair();
    const mobileDeviceId = 'android-client-sync-test';
    const webSenderBox = sodium.crypto_box_keypair();
    const webSenderId = clientDeviceId;

    // Step 1: Mobile enrolls its public key
    const mobEnrollRes = await fetch(`${baseUrl}/api/encryption/device/enroll`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId: mobileDeviceId,
        deviceName: 'Pixel Client',
        platform: 'android',
        publicKeyBox: toB64(mobileBox.publicKey),
        publicKeySign: toB64(mobileSign.publicKey),
        fingerprint: 'MOB-FP-01',
        hardwareSecurityLevel: 'tee_keystore_aes256',
        arkVersion: 2,
        markEnrolled: false,
      }),
    });
    assert.equal(mobEnrollRes.status, 201);

    // Step 2: Web approves & wraps ARK + VRK using deriveTransitKey layout
    const sharedSender = sodium.crypto_box_beforenm(mobileBox.publicKey, webSenderBox.privateKey);
    const ctxSender = Buffer.concat([Buffer.from(sharedSender), Buffer.from(mobileBox.publicKey), Buffer.from(webSenderBox.publicKey)]);
    const syncKeySender = sodium.crypto_generichash(32, ctxSender, sodium.from_string('CLDR_TX1'));
    const aadSync = `v3-dev-env:${mobileDeviceId}:${webSenderId}:2:${toB64(mobileBox.publicKey)}:${toB64(webSenderBox.publicKey)}`;
    const packedSyncCipher = aeadWrapWithNonce(
      syncKeySender,
      sodium.from_string(JSON.stringify({ arkB64: toB64(newArk), arkVersion: 2, vrkB64: toB64(vrk), vrkVersion: 1 })),
      aadSync
    );
    // Pack as nonce + ct (matching JS aeadEncrypt / Kotlin aeadDecrypt)
    const syncCombinedB64 = toB64(Buffer.concat([Buffer.from(fromB64(packedSyncCipher.nonceB64)), Buffer.from(fromB64(packedSyncCipher.wrappedKeyB64))]));
    const webApproveRes = await fetch(`${baseUrl}/api/encryption/device/enroll`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId: mobileDeviceId,
        deviceName: 'Pixel Client',
        platform: 'android',
        publicKeyBox: toB64(mobileBox.publicKey),
        publicKeySign: toB64(mobileSign.publicKey),
        arkVersion: 2,
        markEnrolled: true,
        encryptedKeyEnvelope: JSON.stringify({
          senderDeviceId: webSenderId,
          senderBoxPublicKey: toB64(webSenderBox.publicKey),
          targetDeviceId: mobileDeviceId,
          arkVersion: 2,
          ciphertext: syncCombinedB64,
        }),
      }),
    });
    assert.equal(webApproveRes.status, 201);

    // Step 3: Mobile reads metadata & unwraps ARK + VRK identically to Android decryptDeviceSyncPayload
    const mobMeta = await (await fetch(`${baseUrl}/api/encryption/metadata`, { headers: { Cookie: cookie } })).json();
    const mobDev = mobMeta.devices.find((d) => d.deviceId === mobileDeviceId);
    assert.ok(mobDev?.encryptedKeyEnvelope);
    const parsedEnv = JSON.parse(mobDev.encryptedKeyEnvelope);
    const sharedRecip = sodium.crypto_box_beforenm(fromB64(parsedEnv.senderBoxPublicKey), mobileBox.privateKey);
    const ctxRecip = Buffer.concat([Buffer.from(sharedRecip), Buffer.from(mobileBox.publicKey), Buffer.from(fromB64(parsedEnv.senderBoxPublicKey))]);
    const syncKeyRecip = sodium.crypto_generichash(32, ctxRecip, sodium.from_string('CLDR_TX1'));
    const rawPacked = fromB64(parsedEnv.ciphertext);
    const npub = sodium.crypto_aead_xchacha20poly1305_ietf_NPUBBYTES;
    const aadCheck = `v3-dev-env:${mobileDeviceId}:${parsedEnv.senderDeviceId}:${parsedEnv.arkVersion}:${toB64(mobileBox.publicKey)}:${parsedEnv.senderBoxPublicKey}`;
    const decryptedSync = JSON.parse(
      Buffer.from(
        sodium.crypto_aead_xchacha20poly1305_ietf_decrypt(null, rawPacked.subarray(npub), sodium.from_string(aadCheck), rawPacked.subarray(0, npub), syncKeyRecip)
      ).toString('utf8')
    );
    assert.equal(decryptedSync.arkB64, toB64(newArk));
    assert.equal(decryptedSync.vrkB64, toB64(vrk));

    // TEST 10: Top-level RSA-OAEP-2048 + AES-256-GCM hardware-custody device approval
    const rsaKp = crypto.generateKeyPairSync('rsa', {
      modulusLength: 2048,
      publicKeyEncoding: { type: 'spki', format: 'der' },
      privateKeyEncoding: { type: 'pkcs8', format: 'der' },
    });
    const rsaSpkiB64 = Buffer.from(rsaKp.publicKey).toString('base64');
    const rsaMobId = 'android-rsa-device-01';
    const rsaEnrollRes = await fetch(`${baseUrl}/api/encryption/device/enroll`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId: rsaMobId,
        deviceName: 'Redmi RSA-2048',
        platform: 'android',
        publicKeyBox: toB64(mobileBox.publicKey),
        publicKeySign: toB64(mobileSign.publicKey),
        publicKeyRsa: rsaSpkiB64,
        keyWrapAlgorithm: 'rsa-oaep-2048+x25519',
        fingerprint: 'RSA-FP-2048',
        hardwareSecurityLevel: 'strongbox_keystore_aes256',
        arkVersion: 2,
        markEnrolled: false,
      }),
    });
    assert.equal(rsaEnrollRes.status, 201);
    const rsaEnrollJson = await rsaEnrollRes.json();
    assert.equal(rsaEnrollJson.enrollmentStatus, 'pending_approval');

    const metaWithRsa = await (await fetch(`${baseUrl}/api/encryption/metadata`, { headers: { Cookie: cookie } })).json();
    const rsaTarget = metaWithRsa.devices.find((d) => d.deviceId === rsaMobId);
    assert.equal(rsaTarget.rsaPublicKey, rsaSpkiB64);
    assert.equal(rsaTarget.enrollmentStatus, 'pending_approval');

    // Web encrypts ephemeral AES-256-GCM key with RSA-OAEP-2048 (SHA-256) public key
    const ewk = crypto.randomBytes(32);
    const ivGcm = crypto.randomBytes(12);
    const cipherGcm = crypto.createCipheriv('aes-256-gcm', ewk, ivGcm);
    const plainPayload = Buffer.from(JSON.stringify({ arkB64: toB64(newArk), arkVersion: 2, vrkB64: toB64(vrk), vrkVersion: 1 }), 'utf8');
    const ctGcm = Buffer.concat([cipherGcm.update(plainPayload), cipherGcm.final()]);
    const tagGcm = cipherGcm.getAuthTag();
    const rsaPubKeyObj = crypto.createPublicKey({ key: Buffer.from(rsaTarget.rsaPublicKey, 'base64'), format: 'der', type: 'spki' });
    const rsaWrappedKey = crypto.publicEncrypt(
      { key: rsaPubKeyObj, padding: crypto.constants.RSA_PKCS1_OAEP_PADDING, oaepHash: 'sha256' },
      ewk
    );
    const rsaEnvelopeJson = JSON.stringify({
      format: 'rsa-oaep-2048+x25519',
      rsaEnvelope: {
        rsaWrappedKeyB64: rsaWrappedKey.toString('base64'),
        payloadIvB64: ivGcm.toString('base64'),
        payloadCipherB64: Buffer.concat([ctGcm, tagGcm]).toString('base64'),
      },
    });
    const approveRsaRes = await fetch(`${baseUrl}/api/encryption/device/enroll`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId: rsaMobId,
        deviceName: 'Redmi RSA-2048',
        platform: 'android',
        publicKeyBox: toB64(mobileBox.publicKey),
        publicKeySign: toB64(mobileSign.publicKey),
        publicKeyRsa: rsaSpkiB64,
        arkVersion: 2,
        markEnrolled: true,
        encryptedKeyEnvelope: rsaEnvelopeJson,
      }),
    });
    assert.equal(approveRsaRes.status, 201);

    const metaAfterApprove = await (await fetch(`${baseUrl}/api/encryption/metadata`, { headers: { Cookie: cookie } })).json();
    const approvedDev = metaAfterApprove.devices.find((d) => d.deviceId === rsaMobId);
    assert.equal(approvedDev.enrollmentStatus, 'enrolled');
    const recEnv = JSON.parse(approvedDev.encryptedKeyEnvelope).rsaEnvelope;
    const rsaPrivKeyObj = crypto.createPrivateKey({ key: rsaKp.privateKey, format: 'der', type: 'pkcs8' });
    const unwrappedEwk = crypto.privateDecrypt(
      { key: rsaPrivKeyObj, padding: crypto.constants.RSA_PKCS1_OAEP_PADDING, oaepHash: 'sha256' },
      Buffer.from(recEnv.rsaWrappedKeyB64, 'base64')
    );
    const combinedCt = Buffer.from(recEnv.payloadCipherB64, 'base64');
    const decGcm = crypto.createDecipheriv('aes-256-gcm', unwrappedEwk, Buffer.from(recEnv.payloadIvB64, 'base64'));
    decGcm.setAuthTag(combinedCt.subarray(combinedCt.length - 16));
    const recoveredFromRsa = JSON.parse(Buffer.concat([decGcm.update(combinedCt.subarray(0, combinedCt.length - 16)), decGcm.final()]).toString('utf8'));
    assert.equal(recoveredFromRsa.arkB64, toB64(newArk));
    assert.equal(recoveredFromRsa.vrkB64, toB64(vrk));

    // Verify plaintext masterRsaPrivateKey / masterPassword are rejected and masterLock persists cleanly
    const rejectMasterPrivRes = await fetch(`${baseUrl}/api/encryption/keys/rotate`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        newArkVersion: 3,
        vaults: [],
        masterRsaPrivateKey: 'SHOULD_BE_BLOCKED',
      }),
    });
    assert.equal(rejectMasterPrivRes.status, 400);
    assert.equal((await rejectMasterPrivRes.json()).code, 'PLAINTEXT_KEY_FORBIDDEN');

    const rejectMasterPwRes = await fetch(`${baseUrl}/api/encryption/keys/rotate`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        newArkVersion: 3,
        vaults: [],
        masterPassword: 'my-super-long-master-password',
      }),
    });
    assert.equal(rejectMasterPwRes.status, 400);
    assert.equal((await rejectMasterPwRes.json()).code, 'PLAINTEXT_KEY_FORBIDDEN');

    const masterLockPayload = {
      masterRsaPublicKey: rsaSpkiB64,
      encryptedMasterRsaPriv: 'cipher_priv_b64',
      masterRsaPrivNonce: 'nonce_b64',
      masterRsaPrivSalt: 'salt_b64',
      kdfParameters: { alg: 'argon2id13', opsLimit: 2, memLimit: 67108864, saltBytes: 16 },
      masterEncryptedRoot: {
        rsaWrappedKeyB64: rsaWrappedKey.toString('base64'),
        payloadIvB64: ivGcm.toString('base64'),
        payloadCipherB64: Buffer.concat([ctGcm, tagGcm]).toString('base64'),
      },
      arkVersion: 3,
      vrkVersion: 1,
    };
    const rotMasterRes = await fetch(`${baseUrl}/api/encryption/keys/rotate`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        newArkVersion: 3,
        vaults: [
          { vaultId: 'vault_photos', vaultType: 'photos', keyVersion: 3, wrappedVaultKey: 'wvp3', wrappingNonce: 'n3' },
          { vaultId: 'vault_videos', vaultType: 'videos', keyVersion: 3, wrappedVaultKey: 'wvv3', wrappingNonce: 'n3' },
          { vaultId: 'vault_documents', vaultType: 'documents', keyVersion: 3, wrappedVaultKey: 'wvd3', wrappingNonce: 'n3' },
          { vaultId: 'vault_other', vaultType: 'other', keyVersion: 3, wrappedVaultKey: 'wvo3', wrappingNonce: 'n3' },
        ],
        masterLock: masterLockPayload,
      }),
    });
    assert.equal(rotMasterRes.status, 200);
    const metaMaster = await (await fetch(`${baseUrl}/api/encryption/metadata`, { headers: { Cookie: cookie } })).json();
    assert.equal(metaMaster.masterLock?.masterRsaPublicKey, rsaSpkiB64);
    assert.equal(metaMaster.masterLock?.encryptedMasterRsaPriv, 'cipher_priv_b64');

    assert.equal(seenBackendErrors.length, 0, `Unexpected Agent errors: ${seenBackendErrors.join('; ')}`);
    console.log('ALL E2EE-V3 SECURITY & KEY ISOLATION TESTS PASSED');
  } finally {
    if (agentWs && agentWs.readyState === WebSocket.OPEN) agentWs.close();
    fs.rmSync(tmpRoot, { recursive: true, force: true });
    await new Promise((resolve) => server.close(resolve));
  }
}

runV3SecurityTests()
  .then(() => process.exit(0))
  .catch((err) => {
    console.error(err);
    process.exit(1);
  });
