import assert from 'node:assert/strict';

process.env.USE_INMEMORY_DB = 'true';
process.env.NODE_ENV = 'test';
process.env.SESSION_SECRET = 'test-session-secret-only-for-automated-tests';
process.env.GOOGLE_CLIENT_ID = 'test-client-id';
process.env.GOOGLE_CLIENT_SECRET = 'test-client-secret';

const { createAppServer } = await import('../src/index.js');
const { col } = await import('../src/db/mongo.js');
const { MSG } = await import('../src/ws/protocol.js');
const { default: WebSocket } = await import('ws');

async function runTests() {
  const { server, shutdown } = await createAppServer();
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const port = server.address().port;
  const baseUrl = `http://127.0.0.1:${port}`;

  try {
    // 1. Register user + pair device
    const regRes = await fetch(`${baseUrl}/api/auth/register`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        email: 'vcache@cloudora.local',
        password: 'SuperSecurePassword123!',
        displayName: 'VideoCacheUser',
      }),
    });
    assert.equal(regRes.status, 201);
    const cookie = regRes.headers.get('set-cookie').split(';')[0];
    const regData = await regRes.json();
    const userId = regData.user.id;

    const pairRes = await fetch(`${baseUrl}/api/devices/auto-pair`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ deviceName: 'Redmi Agent VC' }),
    });
    assert.equal(pairRes.status, 201);
    const paired = await pairRes.json();

    // Connect live Agent WebSocket so we can verify STAGE_TO_B2 is NOT called during standard cache playback
    const ws = new WebSocket(`ws://127.0.0.1:${port}/ws/agent`);
    await new Promise((resolve, reject) => {
      ws.once('open', () => {
        ws.send(JSON.stringify({
          protocolVersion: '1.0',
          type: MSG.DEVICE_REGISTER,
          requestId: 'r_vc_1',
          deviceId: paired.deviceId,
          deviceToken: paired.deviceToken,
          deviceName: 'Redmi Agent VC',
          agentVersion: '1.0.0',
          volumes: [],
        }));
      });
      ws.on('message', function onAuth(raw, isBin) {
        if (isBin) return;
        const m = JSON.parse(raw.toString('utf8'));
        if (m.type === MSG.DEVICE_REGISTER_ACK) {
          assert.equal(m.status, 'ok');
          ws.off('message', onAuth);
          resolve();
        }
      });
      ws.once('error', reject);
    });

    // 2. Configure Google Drive account in 'video_cache' role (plus a Tigris S3 staging provider in 'staging')
    const drivesCol = await col('google_drive_accounts');
    await drivesCol.insertOne({
      id: 'gd_vc_001',
      user_id: userId,
      email: 'vcache-drive@cloudora.local',
      enabled: true,
      mode: 'video_cache',
      priority: 1,
      status: 'active',
      quota_bytes: 15 * 1024 * 1024 * 1024,
      used_bytes: 0,
      mock_access_token: 'mock-drive-vc-token',
      video_cache_folder_id: 'mock-vc-folder-1',
    });

    const usageCol = await col('storage_provider_usage');
    await usageCol.updateOne(
      { id: `user:${userId}:provider_controls` },
      {
        $set: {
          id: `user:${userId}:provider_controls`,
          controls: {
            tigris: {
              enabled: true,
              mode: 'staging',
              priority: 1,
              credentials: {
                endpoint: 'https://fly.storage.tigris.dev',
                region: 'auto',
                bucket: 'cloudora-test-tigris',
                accessKeyId: 'tid_test',
                secretAccessKey: 'tsec_test',
              },
            },
          },
        },
      },
      { upsert: true }
    );

    // 3. Verify both web and agent video-cache status report videoCacheAllowed=true
    const webStatusRes = await fetch(`${baseUrl}/api/transfers/video-cache/status`, {
      headers: { Cookie: cookie },
    });
    assert.equal(webStatusRes.status, 200);
    const webStatus = await webStatusRes.json();
    assert.equal(webStatus.enabled, true);
    assert.equal(webStatus.videoCacheAllowed, true);

    const agentStatusRes = await fetch(`${baseUrl}/api/transfers/agent/video-cache/status`, {
      headers: {
        'x-device-id': paired.deviceId,
        'x-device-token': paired.deviceToken,
      },
    });
    assert.equal(agentStatusRes.status, 200);
    const agentStatus = await agentStatusRes.json();
    assert.equal(agentStatus.enabled, true);
    assert.equal(agentStatus.videoCacheAllowed, true);

    // 4. Register a USB/Agent video via POST /api/files/e2ee/batch (with an extra lru_cache S3 key on the row to ensure playback STILL shows video_cache only!)
    const fileId = 'vid_usb_cache_001';
    const batchRes = await fetch(`${baseUrl}/api/files/e2ee/batch`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'x-device-id': paired.deviceId,
        'x-device-token': paired.deviceToken,
      },
      body: JSON.stringify({
        deviceId: paired.deviceId,
        volumeKey: 'microsd',
        items: [
          {
            isDir: false,
            entryId: fileId,
            parentId: 'root',
            relativePath: `.cloudora-vault/${fileId}.clde2`,
            encryptionVersion: 'e2ee-v2',
            keyVersion: 1,
            wrappedFek: 'wrapped_fek_test',
            frameSize: 1048576,
            chunkSize: 1048576,
            size: 10 * (1048576 + 40),
            plainSize: 10 * 1048576,
            encryptedMeta: 'enc_meta_video',
            modifiedAt: new Date().toISOString(),
          },
        ],
      }),
    });
    assert.equal(batchRes.status, 201);

    // 5. Agent stores full playable e2ee-v2 cache bundle (isPreview=false, 10 chunks) into the 'video_cache' Drive account
    const htInitRes = await fetch(`${baseUrl}/api/transfers/agent/video-cache/headtail-init`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'x-device-id': paired.deviceId,
        'x-device-token': paired.deviceToken,
      },
      body: JSON.stringify({
        deviceId: paired.deviceId,
        volumeKey: 'microsd',
        fileId,
        headTailSize: 10 * 1048576,
      }),
    });
    assert.equal(htInitRes.status, 201);
    const htInit = await htInitRes.json();
    assert.equal(htInit.provider, 'gdrive');
    assert.equal(htInit.accountId, 'gd_vc_001');
    assert.ok(htInit.sessionUri);

    const htCompRes = await fetch(`${baseUrl}/api/transfers/agent/video-cache/headtail-complete`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'x-device-id': paired.deviceId,
        'x-device-token': paired.deviceToken,
      },
      body: JSON.stringify({
        deviceId: paired.deviceId,
        volumeKey: 'microsd',
        fileId,
        provider: 'gdrive',
        driveAccountId: 'gd_vc_001',
        driveFileId: 'drive_vc_file_123',
        headSize: 10 * 1048576,
        headChunkCount: 10,
        tailChunkIndex: -1,
        isPreview: false,
        isPartialPreview: false,
      }),
    });
    assert.equal(htCompRes.status, 200);

    // Also populate cloud_cache_key on the metadata row to ensure standard playback strictly uses video_cache only
    const cacheCol = await col('file_metadata_cache');
    await cacheCol.updateOne(
      { entry_id: fileId },
      { $set: { cloud_cache_provider: 'tigris', cloud_cache_key: 'stale-or-full-lru-copy' } }
    );

    // 6. Request standard video playback -> must serve ONLY the video_cache file without STAGE_TO_B2 or lru stageUrl
    let stageRpcTriggered = false;
    const onStageCheck = (raw, isBin) => {
      if (isBin) return;
      const m = JSON.parse(raw.toString('utf8'));
      if (m.type === MSG.STAGE_TO_B2 && m.fileId === fileId) stageRpcTriggered = true;
    };
    ws.on('message', onStageCheck);

    const stdPlanRes = await fetch(
      `${baseUrl}/api/transfers/video-cache/stream-plan?deviceId=${paired.deviceId}&volumeKey=microsd&fileId=${fileId}&quality=standard`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(stdPlanRes.status, 200);
    const stdPlan = await stdPlanRes.json();
    assert.equal(stdPlan.mode, 'preview_only');
    assert.equal(stdPlan.cacheOnly, true);
    assert.equal(stdPlan.isPreview, false); // crucial: decryption uses fileId, NOT prev_fileId
    assert.equal(stdPlan.isPartialPreview, false);
    assert.equal(stdPlan.stageStatus, 'not_needed');
    assert.equal(stdPlan.stageUrl, '');
    assert.equal(stdPlan.headProvider, 'gdrive');
    assert.ok(stdPlan.headTailUrl.includes('drive_vc_file_123'));
    assert.ok(stdPlan.headTailUrl.includes('acknowledgeAbuse=true'));
    assert.equal(stdPlan.headAccessToken, 'mock-drive-vc-token');
    assert.equal(stageRpcTriggered, false, 'Standard playback must not stage from Agent when video_cache exists');

    // Verify drive-proxy validation (requires auth + driveFileId)
    const badProxyRes = await fetch(`${baseUrl}/api/transfers/drive-proxy`, { headers: { Cookie: cookie } });
    assert.equal(badProxyRes.status, 400);

    // 7. Request explicit quality=original -> allowed to fetch full version (cloud_cache_key or Agent stage)
    const origPlanRes = await fetch(
      `${baseUrl}/api/transfers/video-cache/stream-plan?deviceId=${paired.deviceId}&volumeKey=microsd&fileId=${fileId}&quality=original`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(origPlanRes.status, 200);
    const origPlan = await origPlanRes.json();
    assert.equal(origPlan.mode, 'full');
    assert.equal(origPlan.cacheOnly, false);
    assert.equal(origPlan.stageStatus, 'ready');
    assert.ok(origPlan.stageUrl.includes('stale-or-full-lru-copy'));

    ws.off('message', onStageCheck);

    // 8. Verify delivery /ack preserves storage_backend='hybrid' when video_cache exists
    const jobsCol = await col('delivery_jobs');
    await jobsCol.insertOne({
      id: 'job_vc_preserve_1',
      user_id: userId,
      dest_device_id: paired.deviceId,
      volume_key: 'microsd',
      file_id: fileId,
      parent_id: 'root',
      provider: 'tigris',
      object_key: 'staging/vid_obj_1',
      encrypted_meta: 'enc_meta_video',
      wrapped_fek: 'wrapped_fek_test',
      plain_size: 10 * 1048576,
      encrypted_size: 10 * (1048576 + 40),
      status: 'WAITING_FOR_AGENT',
    });
    const ackRes = await fetch(`${baseUrl}/api/delivery/jobs/job_vc_preserve_1/ack`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'x-device-id': paired.deviceId,
        'x-device-token': paired.deviceToken,
      },
      body: JSON.stringify({ localPath: `.cloudora-vault/${fileId}.clde2`, immediateCleanup: false }),
    });
    assert.equal(ackRes.status, 200);
    const postAckDoc = await cacheCol.findOne({ entry_id: fileId });
    assert.equal(postAckDoc.storage_backend, 'hybrid');

    // 9. Seekable e2ee-v3 upload/init -> upload/finish preserves e2ee-v3 + vaultId + empty streamHeader
    const v3VidId = 'vid_v3_seek_001';
    let uploadFinishSeen = false;
    ws.on('message', function onUp(raw, isBin) {
      if (isBin) return;
      const m = JSON.parse(raw.toString('utf8'));
      if (m.type === MSG.UPLOAD_START && m.fileId === v3VidId) {
        ws.send(JSON.stringify({ type: 'UPLOAD_START_ACK', requestId: m.requestId, status: 'ok', offset: 0 }));
      } else if (m.type === MSG.UPLOAD_COMPLETE) {
        uploadFinishSeen = true;
        ws.send(JSON.stringify({ type: MSG.UPLOAD_COMPLETE, requestId: m.requestId, status: 'ok', relativePath: 'clip.mp4', size: 1048616 }));
        ws.off('message', onUp);
      }
    });
    const upInitRes = await fetch(`${baseUrl}/api/transfers/upload/init`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({
        deviceId: paired.deviceId,
        volumeKey: 'internal',
        fileId: v3VidId,
        parentId: 'root',
        encryptionVersion: 'e2ee-v3',
        wrappedFek: 'wfek_v3_vid',
        keyWrapNonce: 'nonce_v3_vid',
        vaultId: 'vault_videos',
        vaultKeyVersion: 2,
        keyVersion: 2,
        frameSize: 1048576,
        streamHeader: '',
        encryptedMeta: 'emeta_v3_vid',
        totalSize: 1048616,
        plainSize: 1048576,
        chunkSize: 1048576,
      }),
    });
    assert.equal(upInitRes.status, 201);
    const upInitJson = await upInitRes.json();
    const upFinRes = await fetch(`${baseUrl}/api/transfers/upload/finish`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: cookie },
      body: JSON.stringify({ transferId: upInitJson.transferId }),
    });
    assert.equal(upFinRes.status, 201);
    assert.equal(uploadFinishSeen, true);
    const v3Doc = await cacheCol.findOne({ entry_id: v3VidId });
    assert.equal(v3Doc.encryption_version, 'e2ee-v3');
    assert.equal(v3Doc.vault_id, 'vault_videos');
    assert.equal(v3Doc.stream_header, '');

    // 10. Configure Google Drive in 'agent_retrieve' role & verify stream-plan quality=original triggers background persistence + on-demand-complete keeps e2ee-v3
    await drivesCol.insertOne({
      id: 'gd_ret_001',
      user_id: userId,
      email: 'retrieve-drive@cloudora.local',
      enabled: true,
      mode: 'agent_retrieve',
      priority: 1,
      status: 'active',
      quota_bytes: 15 * 1024 * 1024 * 1024,
      used_bytes: 0,
      mock_access_token: 'mock-drive-ret-token',
    });
    const bgStageP = new Promise((resolve) => {
      ws.on('message', function onBg(raw, isBin) {
        if (isBin) return;
        const m = JSON.parse(raw.toString('utf8'));
        if (m.type === MSG.STAGE_TO_DRIVE_ON_DEMAND && m.fileId === v3VidId) {
          ws.off('message', onBg);
          resolve(m);
        }
      });
    });
    const origBgRes = await fetch(
      `${baseUrl}/api/transfers/video-cache/stream-plan?deviceId=${paired.deviceId}&volumeKey=internal&fileId=${v3VidId}&quality=original`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(origBgRes.status, 200);
    const bgStageMsg = await bgStageP;
    assert.equal(bgStageMsg.provider, 'gdrive');
    assert.equal(bgStageMsg.driveAccountId, 'gd_ret_001');

    // Simulate Agent finishing upload to agent_retrieve Drive -> must preserve e2ee-v3 (no e2ee-v2 downgrade!)
    const odCompRes = await fetch(`${baseUrl}/api/transfers/on-demand-complete`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'x-device-id': paired.deviceId,
        'x-device-token': paired.deviceToken,
      },
      body: JSON.stringify({
        deviceId: paired.deviceId,
        volumeKey: 'internal',
        fileId: v3VidId,
        requestId: bgStageMsg.requestId,
        provider: 'gdrive',
        driveAccountId: 'gd_ret_001',
        driveFileId: 'drive_full_ret_999',
        size: 1048616,
        reencryptedVersion: 'e2ee-v2',
        chunkSize: 1048576,
      }),
    });
    assert.equal(odCompRes.status, 200);
    const postOdDoc = await cacheCol.findOne({ entry_id: v3VidId });
    assert.equal(postOdDoc.encryption_version, 'e2ee-v3');
    assert.equal(postOdDoc.drive_file_id, 'drive_full_ret_999');

    // Now disconnect Agent and verify full video STILL resolves & streams directly from agent_retrieve Drive
    ws.terminate();
    await new Promise((r) => setTimeout(r, 100));
    const offlineOrigPlanRes = await fetch(
      `${baseUrl}/api/transfers/video-cache/stream-plan?deviceId=${paired.deviceId}&volumeKey=internal&fileId=${v3VidId}&quality=original`,
      { headers: { Cookie: cookie } }
    );
    assert.equal(offlineOrigPlanRes.status, 200);
    const offlineOrigPlan = await offlineOrigPlanRes.json();
    assert.equal(offlineOrigPlan.stageStatus, 'ready');
    assert.equal(offlineOrigPlan.stageProvider, 'gdrive');
    assert.ok(offlineOrigPlan.stageUrl.includes('drive_full_ret_999'));
    assert.equal(offlineOrigPlan.stageAccessToken, 'mock-drive-ret-token');

    console.log('✅ All video_cache role routing, e2ee-v3 key hierarchy, agent_retrieve persistence & offline playback tests PASSED!');
  } finally {
    await shutdown();
  }
}

runTests().catch((err) => {
  console.error('❌ video_cache role test failed:', err);
  process.exit(1);
});
