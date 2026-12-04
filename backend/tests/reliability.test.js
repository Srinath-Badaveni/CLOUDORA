import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import http from 'node:http';

process.env.USE_INMEMORY_DB = 'true';
process.env.NODE_ENV = 'test';
process.env.SESSION_SECRET = 'test-session-secret-only-for-automated-tests';
process.env.MAX_DOWNLOADS_PER_DEVICE = '2';

const { createAppServer } = await import('../src/index.js');
const { config } = await import('../src/config.js');
const {
  decodeBinaryFrame,
  encodeBinaryFrame,
  getActiveDownloadCount,
  getDevicePresence,
  isDeviceConnected,
} = await import('../src/ws/agentHub.js');
const { MSG } = await import('../src/ws/protocol.js');
const { default: WebSocket } = await import('ws');

function connectWs(url) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url);
    ws.once('open', () => resolve(ws));
    ws.once('error', reject);
  });
}

function nextJson(ws, predicate = () => true, timeoutMs = 5000) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      ws.off('message', onMsg);
      reject(new Error('Timed out waiting for WebSocket message'));
    }, timeoutMs);

    function onMsg(raw, isBinary) {
      if (isBinary) return;
      const msg = JSON.parse(raw.toString('utf8'));
      if (predicate(msg)) {
        clearTimeout(timer);
        ws.off('message', onMsg);
        resolve(msg);
      }
    }
    ws.on('message', onMsg);
  });
}

async function runTests() {
  const { server, shutdown } = await createAppServer();
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const port = server.address().port;
  const baseUrl = `http://127.0.0.1:${port}`;
  const wsUrl = `ws://127.0.0.1:${port}/ws/agent`;

  let ws1 = null;
  let ws2 = null;
  let ws3 = null;

  try {
    // Setup owner + paired device
    const regRes = await fetch(`${baseUrl}/api/auth/register`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        email: 'reliability@cloudora.local',
        password: 'SuperSecurePassword123!',
        displayName: 'ReliabilityOwner',
      }),
    });
    assert.equal(regRes.status, 201);
    const cookie = regRes.headers.get('set-cookie').split(';')[0];

    const pairRes = await fetch(`${baseUrl}/api/devices/pair`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ deviceName: 'Redmi Test' }),
    });
    assert.equal(pairRes.status, 201);
    const { code } = await pairRes.json();

    const completeRes = await fetch(`${baseUrl}/api/devices/complete-pairing`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ code, deviceName: 'Redmi Test' }),
    });
    assert.equal(completeRes.status, 201);
    const { deviceId, deviceToken } = await completeRes.json();

    // 1. Unknown device ID mismatch closes with 4003
    ws1 = await connectWs(wsUrl);
    const badClosePromise = new Promise((resolve) => ws1.once('close', (c) => resolve(c)));
    ws1.send(JSON.stringify({
      protocolVersion: '1.0',
      type: MSG.DEVICE_REGISTER,
      requestId: 'bad-1',
      deviceId: 'redmi-does-not-exist',
      deviceToken: 'bad-token',
    }));
    const badCloseCode = await badClosePromise;
    assert.equal(badCloseCode, 4003);

    // 2. Agent connects and registers cleanly
    ws1 = await connectWs(wsUrl);
    const ackPromise = nextJson(ws1, (m) => m.type === MSG.DEVICE_REGISTER_ACK);
    ws1.send(JSON.stringify({
      protocolVersion: '1.0',
      type: MSG.DEVICE_REGISTER,
      requestId: 'reg-1',
      deviceId,
      deviceToken,
      deviceName: 'Redmi Test',
      agentVersion: '1.0.0',
      volumes: [],
    }));
    const ack = await ackPromise;
    assert.equal(ack.status, 'ok');
    assert.equal(isDeviceConnected(deviceId), true);
    assert.equal(getDevicePresence(deviceId).code, 'ONLINE');

    // 3. Heartbeat + HEARTBEAT_ACK
    const hbAckPromise = nextJson(ws1, (m) => m.type === MSG.HEARTBEAT_ACK);
    ws1.send(JSON.stringify({
      protocolVersion: '1.0',
      type: MSG.HEARTBEAT,
      requestId: 'hb-1',
      deviceId,
    }));
    const hbAck = await hbAckPromise;
    assert.equal(hbAck.requestId, 'hb-1');

    // 4. Duplicate/replacement connection: ws2 replaces ws1 without 503 gap, and ws1 close doesn't delete ws2
    ws2 = await connectWs(wsUrl);
    const ws1Closed = new Promise((resolve) => ws1.once('close', (c) => resolve(c)));
    const ack2Promise = nextJson(ws2, (m) => m.type === MSG.DEVICE_REGISTER_ACK);
    ws2.send(JSON.stringify({
      protocolVersion: '1.0',
      type: MSG.DEVICE_REGISTER,
      requestId: 'reg-2',
      deviceId,
      deviceToken,
      deviceName: 'Redmi Test',
      agentVersion: '1.0.0',
      volumes: [],
    }));
    const ack2 = await ack2Promise;
    assert.equal(ack2.status, 'ok');
    assert.equal(await ws1Closed, 4000);
    // Give event loop a tick after ws1 close
    await new Promise((r) => setTimeout(r, 30));
    assert.equal(isDeviceConnected(deviceId), true);
    assert.equal(getDevicePresence(deviceId).code, 'ONLINE');

    // 5. Multi-chunk video stream (>4 MiB frame split into 512 KiB wire chunks) + headers
    const totalBytes = 4 * 1024 * 1024 + 17 + 1024;
    const fakeCipher = crypto.randomBytes(totalBytes);
    const wireChunkSize = 512 * 1024;

    const dlReqPromise = nextJson(ws2, (m) => m.type === MSG.DOWNLOAD_REQUEST);
    const dlFetchPromise = fetch(
      `${baseUrl}/api/transfers/download?deviceId=${deviceId}&volumeKey=internal&path=video.mp4.clde`,
      { headers: { Cookie: cookie } }
    );
    const dlReq = await dlReqPromise;
    let offset = 0;
    let chunkIndex = 0;
    while (offset < fakeCipher.length) {
      const end = Math.min(fakeCipher.length, offset + wireChunkSize);
      const slice = fakeCipher.subarray(offset, end);
      const frame = encodeBinaryFrame({
        protocolVersion: '1.0',
        type: MSG.DOWNLOAD_CHUNK,
        requestId: dlReq.requestId,
        transferId: dlReq.transferId,
        deviceId,
        chunkIndex,
        offset,
        length: slice.length,
        totalSize: fakeCipher.length,
      }, slice);
      ws2.send(frame, { binary: true });
      offset = end;
      chunkIndex++;
    }
    ws2.send(JSON.stringify({
      protocolVersion: '1.0',
      type: MSG.DOWNLOAD_COMPLETE,
      requestId: dlReq.requestId,
      transferId: dlReq.transferId,
      deviceId,
      status: 'ok',
      totalSize: fakeCipher.length,
    }));

    const dlRes = await dlFetchPromise;
    assert.equal(dlRes.status, 200);
    assert.equal(dlRes.headers.get('x-accel-buffering'), 'no');
    assert.equal(dlRes.headers.get('cache-control'), 'no-store');
    const receivedBuf = Buffer.from(await dlRes.arrayBuffer());
    assert.equal(receivedBuf.equals(fakeCipher), true);
    assert.equal(getActiveDownloadCount(deviceId), 0);

    // 6. Out-of-order chunk rejection
    const oooReqPromise = nextJson(ws2, (m) => m.type === MSG.DOWNLOAD_REQUEST);
    const oooFetchPromise = fetch(
      `${baseUrl}/api/transfers/download?deviceId=${deviceId}&volumeKey=internal&path=ooo.mp4`,
      { headers: { Cookie: cookie } }
    );
    const oooReq = await oooReqPromise;
    const oooCancelPromise = nextJson(ws2, (m) => m.type === 'TRANSFER_CANCEL' && m.transferId === oooReq.transferId);
    ws2.send(encodeBinaryFrame({
      protocolVersion: '1.0',
      type: MSG.DOWNLOAD_CHUNK,
      transferId: oooReq.transferId,
      chunkIndex: 1, // out of order (expected 0)
      offset: 0,
      length: 10,
      totalSize: 10,
    }, Buffer.alloc(10, 1)), { binary: true });
    const oooRes = await oooFetchPromise;
    assert.equal(oooRes.status, 502);
    const oooJson = await oooRes.json();
    assert.equal(oooJson.code, 'INVALID_CHUNK_ORDER');
    await oooCancelPromise;
    assert.equal(getActiveDownloadCount(deviceId), 0);

    // 7. Client HTTP disconnect triggers TRANSFER_CANCEL on agent
    const abortReqPromise = nextJson(ws2, (m) => m.type === MSG.DOWNLOAD_REQUEST);
    const clientAbortReq = http.get(`${baseUrl}/api/transfers/download?deviceId=${deviceId}&volumeKey=internal&path=abort.mp4`, {
      headers: { Cookie: cookie },
    });
    clientAbortReq.on('error', () => {});
    const abortDlReq = await abortReqPromise;
    const cancelRpcPromise = nextJson(ws2, (m) => m.type === MSG.TRANSFER_CANCEL && m.transferId === abortDlReq.transferId);
    clientAbortReq.destroy();
    const cancelRpc = await cancelRpcPromise;
    assert.equal(cancelRpc.transferId, abortDlReq.transferId);
    assert.equal(getActiveDownloadCount(deviceId), 0);

    // 8. Concurrent download limit (MAX_DOWNLOADS_PER_DEVICE = 2)
    const r1P = nextJson(ws2, (m) => m.type === MSG.DOWNLOAD_REQUEST);
    const c1 = http.get(`${baseUrl}/api/transfers/download?deviceId=${deviceId}&volumeKey=internal&path=c1.mp4`, { headers: { Cookie: cookie } });
    c1.on('error', () => {});
    await r1P;
    const r2P = nextJson(ws2, (m) => m.type === MSG.DOWNLOAD_REQUEST);
    const c2 = http.get(`${baseUrl}/api/transfers/download?deviceId=${deviceId}&volumeKey=internal&path=c2.mp4`, { headers: { Cookie: cookie } });
    c2.on('error', () => {});
    await r2P;
    const c3Res = await fetch(`${baseUrl}/api/transfers/download?deviceId=${deviceId}&volumeKey=internal&path=c3.mp4`, { headers: { Cookie: cookie } });
    assert.equal(c3Res.status, 429);
    const c3Json = await c3Res.json();
    assert.equal(c3Json.code, 'RATE_LIMIT_EXCEEDED');
    c1.destroy();
    c2.destroy();
    await new Promise((r) => setTimeout(r, 50));
    assert.equal(getActiveDownloadCount(deviceId), 0);

    // 9. Heartbeat timeout returns DEVICE_HEARTBEAT_TIMEOUT (503)
    const origTimeout = config.heartbeatTimeoutMs;
    config.heartbeatTimeoutMs = 100;
    await new Promise((r) => setTimeout(r, 150));
    const presenceAfterTimeout = getDevicePresence(deviceId);
    assert.equal(presenceAfterTimeout.connected, false);
    assert.equal(presenceAfterTimeout.code, 'DEVICE_HEARTBEAT_TIMEOUT');
    const timeoutRes = await fetch(`${baseUrl}/api/transfers/download?deviceId=${deviceId}&volumeKey=internal&path=timeout.mp4`, {
      headers: { Cookie: cookie },
    });
    assert.equal(timeoutRes.status, 503);
    const timeoutJson = await timeoutRes.json();
    assert.equal(timeoutJson.code, 'DEVICE_HEARTBEAT_TIMEOUT');
    config.heartbeatTimeoutMs = origTimeout;

    // 10. Reconnect after timeout restores ONLINE and exposes agentBoxPub
    ws3 = await connectWs(wsUrl);
    const ack3P = nextJson(ws3, (m) => m.type === MSG.DEVICE_REGISTER_ACK);
    ws3.send(JSON.stringify({
      protocolVersion: '1.0',
      type: MSG.DEVICE_REGISTER,
      requestId: 'reg-3',
      deviceId,
      deviceToken,
      deviceName: 'Redmi Test',
      agentVersion: '1.0.0',
      agentBoxPub: 'test-agent-x25519-pub-b64',
      volumes: [],
    }));
    const ack3 = await ack3P;
    assert.equal(ack3.status, 'ok');
    assert.equal(getDevicePresence(deviceId).code, 'ONLINE');

    // 11. e2ee-meta returns agentBoxPub and /range dispatches DOWNLOAD_RANGE_REQUEST
    const metaRes = await fetch(`${baseUrl}/api/transfers/e2ee-meta?deviceId=${deviceId}&volumeKey=internal&path=video.mp4`, {
      headers: { Cookie: cookie },
    });
    assert.equal(metaRes.status, 200);
    const metaJson = await metaRes.json();
    assert.equal(metaJson.agentBoxPub, 'test-agent-x25519-pub-b64');

    const rangeReqP = nextJson(ws3, (m) => m.type === MSG.DOWNLOAD_RANGE_REQUEST);
    const rangeFetchP = fetch(
      `${baseUrl}/api/transfers/range?deviceId=${deviceId}&volumeKey=internal&path=video.mp4&offset=1024&length=512&clientEphPub=client-eph-pub&sealedKey=sealed-fek`,
      { headers: { Cookie: cookie } }
    );
    const rangeReq = await rangeReqP;
    assert.equal(rangeReq.offset, 1024);
    assert.equal(rangeReq.length, 512);
    assert.equal(rangeReq.clientEphPub, 'client-eph-pub');
    assert.equal(rangeReq.sealedKey, 'sealed-fek');

    const rangeSlice = crypto.randomBytes(512);
    ws3.send(encodeBinaryFrame({
      protocolVersion: '1.0',
      type: MSG.DOWNLOAD_CHUNK,
      requestId: rangeReq.requestId,
      transferId: rangeReq.transferId,
      deviceId,
      chunkIndex: 0,
      offset: 1024,
      length: rangeSlice.length,
      totalSize: 1048576,
    }, rangeSlice), { binary: true });
    ws3.send(JSON.stringify({
      protocolVersion: '1.0',
      type: MSG.DOWNLOAD_COMPLETE,
      requestId: rangeReq.requestId,
      transferId: rangeReq.transferId,
      deviceId,
      status: 'ok',
      totalSize: 1048576,
    }));

    const rangeRes = await rangeFetchP;
    assert.equal(rangeRes.status, 200);
    assert.equal(rangeRes.headers.get('x-cloudora-transit-e2ee'), 'transit-e2ee-v1');
    assert.equal(rangeRes.headers.get('x-cloudora-plain-total'), '1048576');
    const rangeBuf = Buffer.from(await rangeRes.arrayBuffer());
    assert.equal(rangeBuf.equals(rangeSlice), true);

    console.log('✅ All 11 Cloudora Connection & Video Transfer Reliability Tests PASSED!');
  } finally {
    try { ws1?.terminate(); } catch {}
    try { ws2?.terminate(); } catch {}
    try { ws3?.terminate(); } catch {}
    await shutdown();
  }
}

runTests().catch((err) => {
  console.error('❌ Reliability test failed:', err);
  process.exit(1);
});
