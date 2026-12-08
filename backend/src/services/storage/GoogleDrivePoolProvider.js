import crypto from 'crypto';
import { config } from '../../config.js';
import { col } from '../../db/mongo.js';
import { sealSecret, unsealSecret } from '../../utils/secretSeal.js';

const GOOGLE_AUTH_URL = 'https://accounts.google.com/o/oauth2/v2/auth';
const GOOGLE_TOKEN_URL = 'https://oauth2.googleapis.com/token';
const GOOGLE_USERINFO_URL = 'https://www.googleapis.com/oauth2/v2/userinfo';
const GOOGLE_DRIVE_API = 'https://www.googleapis.com/drive/v3';
const GOOGLE_DRIVE_UPLOAD = 'https://www.googleapis.com/upload/drive/v3';

const DRIVE_SCOPES = [
  'https://www.googleapis.com/auth/drive.file',
  'https://www.googleapis.com/auth/userinfo.email',
].join(' ');

// In-memory short-lived access token cache: accountId -> { accessToken, expiresAtMs }
const accessTokenCache = new Map();

function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
}

async function fetchWithRetry(url, init = {}, maxRetries = 3) {
  let attempt = 0;
  while (true) {
    const resp = await fetch(url, init);
    if ((resp.status === 429 || resp.status >= 500) && attempt < maxRetries) {
      const retryAfter = Number(resp.headers.get('retry-after') || 0);
      const jitter = Math.floor(Math.random() * 250);
      const backoffMs = retryAfter > 0 ? retryAfter * 1000 : Math.min(5000, 350 * 2 ** attempt) + jitter;
      await sleep(backoffMs);
      attempt += 1;
      continue;
    }
    return resp;
  }
}

export function resolveOAuthClientCredentials(accountDoc = null, override = {}) {
  const customClientId =
    override.clientId ||
    (accountDoc?.sealed_client_id ? unsealSecret(accountDoc.sealed_client_id) : '');
  const customClientSecret =
    override.clientSecret ||
    (accountDoc?.sealed_client_secret ? unsealSecret(accountDoc.sealed_client_secret) : '');
  const clientId = String(customClientId || config.googleDrive.clientId || '').trim();
  const clientSecret = String(customClientSecret || config.googleDrive.clientSecret || '').trim();
  return { clientId, clientSecret };
}

export function isGoogleOAuthAvailable(override = {}) {
  const { clientId, clientSecret } = resolveOAuthClientCredentials(null, override);
  return Boolean(clientId && clientSecret);
}

export async function saveUserGoogleOAuthApp(userId, { clientId, clientSecret, redirectUri = '' }) {
  const cleanId = String(clientId || '').trim();
  const cleanSecret = String(clientSecret || '').trim();
  const cleanRedirect = String(redirectUri || '').trim();
  if (!cleanId || !cleanSecret) {
    throw Object.assign(new Error('Google Client ID and Client Secret are required'), { status: 400 });
  }
  const cfgCol = await col('cloud_provider_configs');
  const id = `${userId}:gdrive_oauth`;
  const now = new Date();
  await cfgCol.updateOne(
    { id },
    {
      $set: {
        id,
        user_id: String(userId),
        provider: 'gdrive_oauth',
        sealed_config: sealSecret(JSON.stringify({ clientId: cleanId, clientSecret: cleanSecret, redirectUri: cleanRedirect })),
        updated_at: now,
      },
      $setOnInsert: { created_at: now },
    },
    { upsert: true }
  );
  return { clientId: cleanId, redirectUri: cleanRedirect };
}

export async function getUserGoogleOAuthApp(userId) {
  if (!userId) return null;
  const cfgCol = await col('cloud_provider_configs');
  const doc = await cfgCol.findOne({ id: `${userId}:gdrive_oauth` });
  if (!doc?.sealed_config) return null;
  try {
    const parsed = JSON.parse(unsealSecret(doc.sealed_config));
    if (parsed?.clientId && parsed?.clientSecret) {
      return {
        clientId: String(parsed.clientId),
        clientSecret: String(parsed.clientSecret),
        redirectUri: String(parsed.redirectUri || ''),
      };
    }
  } catch {
    return null;
  }
  return null;
}

export function buildGoogleAuthUrl({ state, redirectUri, clientId }) {
  const resolvedClientId = String(clientId || config.googleDrive.clientId || '').trim();
  const resolvedRedirect = String(redirectUri || config.googleDrive.redirectUri || '').trim();
  if (!resolvedClientId || !resolvedRedirect) {
    throw Object.assign(
      new Error('Google OAuth Client ID and Redirect URI must be configured'),
      { status: 400 }
    );
  }
  const params = new URLSearchParams({
    client_id: resolvedClientId,
    redirect_uri: resolvedRedirect,
    response_type: 'code',
    scope: DRIVE_SCOPES,
    access_type: 'offline',
    prompt: 'select_account consent',
    include_granted_scopes: 'true',
    state: String(state || ''),
  });
  return `${GOOGLE_AUTH_URL}?${params.toString()}`;
}

export async function exchangeGoogleAuthCode({ code, redirectUri, clientId, clientSecret }) {
  const creds = resolveOAuthClientCredentials(null, { clientId, clientSecret });
  const resolvedRedirect = String(redirectUri || config.googleDrive.redirectUri || '').trim();
  if (!creds.clientId || !creds.clientSecret || !resolvedRedirect) {
    throw Object.assign(new Error('Missing Google OAuth client credentials or redirect URI'), {
      status: 400,
    });
  }
  const body = new URLSearchParams({
    code: String(code),
    client_id: creds.clientId,
    client_secret: creds.clientSecret,
    redirect_uri: resolvedRedirect,
    grant_type: 'authorization_code',
  });
  const resp = await fetchWithRetry(GOOGLE_TOKEN_URL, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: body.toString(),
  });
  const json = await resp.json().catch(() => ({}));
  if (!resp.ok || !json.access_token) {
    throw Object.assign(
      new Error(json.error_description || json.error || 'Google OAuth code exchange failed'),
      { status: 400 }
    );
  }
  return {
    accessToken: json.access_token,
    refreshToken: json.refresh_token || '',
    expiresInSec: Number(json.expires_in || 3600),
  };
}

export async function fetchGoogleUserEmail(accessToken) {
  const resp = await fetchWithRetry(GOOGLE_USERINFO_URL, {
    headers: { Authorization: `Bearer ${accessToken}` },
  });
  const json = await resp.json().catch(() => ({}));
  if (!resp.ok) return '';
  return String(json.email || '').trim();
}

export async function mintAccessTokenForAccount(accountDoc) {
  if (!accountDoc || accountDoc.enabled === false || accountDoc.mode === 'disabled') {
    throw Object.assign(new Error('Google Drive account is disabled'), { status: 400 });
  }
  if (accountDoc.mock_access_token) {
    return accountDoc.mock_access_token;
  }
  const cached = accessTokenCache.get(accountDoc.id);
  if (cached && cached.expiresAtMs > Date.now() + 60_000) {
    return cached.accessToken;
  }

  const refreshToken = unsealSecret(accountDoc.encrypted_refresh_token);
  if (!refreshToken) {
    throw Object.assign(new Error(`Google Drive account "${accountDoc.email || accountDoc.id}" missing refresh token`), {
      status: 401,
    });
  }
  const { clientId, clientSecret } = resolveOAuthClientCredentials(accountDoc);
  if (!clientId || !clientSecret) {
    throw Object.assign(new Error('Google OAuth Client ID/Secret not configured on server or account'), {
      status: 500,
    });
  }

  const body = new URLSearchParams({
    client_id: clientId,
    client_secret: clientSecret,
    refresh_token: refreshToken,
    grant_type: 'refresh_token',
  });
  const resp = await fetchWithRetry(GOOGLE_TOKEN_URL, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: body.toString(),
  });
  const json = await resp.json().catch(() => ({}));
  if (!resp.ok || !json.access_token) {
    if (json.error === 'invalid_grant') {
      const drivesCol = await col('google_drive_accounts');
      await drivesCol
        .updateOne(
          { id: accountDoc.id },
          { $set: { status: 'reauth_required', last_error: 'OAuth refresh token expired or revoked', updated_at: new Date() } }
        )
        .catch(() => {});
    }
    throw Object.assign(
      new Error(json.error_description || json.error || 'Failed to refresh Google Drive token'),
      { status: 401 }
    );
  }

  const expiresInSec = Number(json.expires_in || 3600);
  accessTokenCache.set(accountDoc.id, {
    accessToken: json.access_token,
    expiresAtMs: Date.now() + expiresInSec * 1000,
  });
  if (accountDoc.status !== 'connected') {
    const drivesCol = await col('google_drive_accounts');
    await drivesCol
      .updateOne({ id: accountDoc.id }, { $set: { status: 'connected', last_error: null, updated_at: new Date() } })
      .catch(() => {});
  }
  return json.access_token;
}

async function ensureDriveFolder(accountDoc, fieldName, folderName) {
  if (accountDoc[fieldName]) return accountDoc[fieldName];
  if (accountDoc.mock_access_token) return `mock-${fieldName}`;
  const accessToken = await mintAccessTokenForAccount(accountDoc);

  // Check if folder already exists inside app-created scope
  const q = encodeURIComponent(
    `name='${folderName.replace(/'/g, "\\'")}' and mimeType='application/vnd.google-apps.folder' and trashed=false`
  );
  const searchResp = await fetchWithRetry(`${GOOGLE_DRIVE_API}/files?q=${q}&fields=files(id,name)&pageSize=1`, {
    headers: { Authorization: `Bearer ${accessToken}` },
  });
  const searchJson = await searchResp.json().catch(() => ({}));
  let folderId = searchJson?.files?.[0]?.id || '';

  if (!folderId) {
    const createResp = await fetchWithRetry(`${GOOGLE_DRIVE_API}/files`, {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${accessToken}`,
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({
        name: folderName,
        mimeType: 'application/vnd.google-apps.folder',
      }),
    });
    const createJson = await createResp.json().catch(() => ({}));
    if (!createResp.ok || !createJson.id) {
      throw new Error(createJson?.error?.message || `Failed to create ${folderName} folder in Google Drive`);
    }
    folderId = createJson.id;
  }

  const drivesCol = await col('google_drive_accounts');
  await drivesCol.updateOne(
    { id: accountDoc.id },
    { $set: { [fieldName]: folderId, updated_at: new Date() } }
  );
  return folderId;
}

export async function ensureDriveVaultFolder(accountDoc, folderName = 'cloudora-vault') {
  return ensureDriveFolder(accountDoc, 'root_folder_id', folderName);
}

export async function ensureDriveThumbFolder(accountDoc, folderName = 'cloudora-thumbnails') {
  return ensureDriveFolder(accountDoc, 'thumb_folder_id', folderName);
}

export async function ensureDriveVideoCacheFolder(accountDoc, folderName = 'cloudora-video-cache') {
  return ensureDriveFolder(accountDoc, 'video_cache_folder_id', folderName);
}

export async function refreshDriveAccountQuota(accountDoc) {
  if (accountDoc.mock_access_token) {
    return {
      limitBytes: Number(accountDoc.limit_bytes || config.googleDrive.defaultLimitBytes),
      driveReportedUsedBytes: Number(accountDoc.drive_reported_used_bytes || 0),
    };
  }
  const accessToken = await mintAccessTokenForAccount(accountDoc);
  const resp = await fetchWithRetry(`${GOOGLE_DRIVE_API}/about?fields=storageQuota,user`, {
    headers: { Authorization: `Bearer ${accessToken}` },
  });
  const json = await resp.json().catch(() => ({}));
  if (!resp.ok) {
    throw new Error(json?.error?.message || 'Failed to fetch Google Drive quota');
  }
  const quota = json.storageQuota || {};
  const limitBytes = Number(quota.limit || accountDoc.limit_bytes || config.googleDrive.defaultLimitBytes);
  const usedBytes = Number(quota.usage || 0);
  const email = String(json.user?.emailAddress || accountDoc.email || '').trim();
  const drivesCol = await col('google_drive_accounts');
  await drivesCol.updateOne(
    { id: accountDoc.id },
    {
      $set: {
        ...(email ? { email } : {}),
        limit_bytes: limitBytes,
        drive_reported_used_bytes: usedBytes,
        last_quota_check_at: new Date(),
        updated_at: new Date(),
      },
    }
  );
  return { limitBytes, driveReportedUsedBytes: usedBytes, email };
}

export async function generateDriveIds(accountDoc, count = 10) {
  if (accountDoc.mock_access_token) {
    return Array.from({ length: count }, () => `mock_${crypto.randomBytes(8).toString('hex')}`);
  }
  const accessToken = await mintAccessTokenForAccount(accountDoc);
  const safeCount = Math.min(100, Math.max(1, Number(count) || 1));
  const resp = await fetchWithRetry(`${GOOGLE_DRIVE_API}/files/generateIds?count=${safeCount}&space=drive`, {
    headers: { Authorization: `Bearer ${accessToken}` },
  });
  const json = await resp.json().catch(() => ({}));
  if (!resp.ok || !Array.isArray(json.ids)) {
    throw new Error(json?.error?.message || 'Failed to generate Drive file IDs');
  }
  return json.ids;
}

export async function initiateDriveResumableUpload({
  accountDoc,
  fileName,
  sizeBytes = 0,
  mimeType = 'application/octet-stream',
  origin = '',
  preGeneratedId = '',
  folderType = 'vault',
  strictLength = false,
}) {
  const folderId =
    folderType === 'thumbnails'
      ? await ensureDriveThumbFolder(accountDoc)
      : folderType === 'video_cache'
      ? await ensureDriveVideoCacheFolder(accountDoc)
      : await ensureDriveVaultFolder(accountDoc);
  const accessToken = await mintAccessTokenForAccount(accountDoc);
  if (accountDoc.mock_access_token) {
    const mockId = preGeneratedId || `mock_${crypto.randomBytes(8).toString('hex')}`;
    return {
      accountId: accountDoc.id,
      driveFileId: mockId,
      sessionUri: `https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&upload_id=${mockId}`,
      accessToken,
      folderId,
    };
  }

  const metadata = {
    name: String(fileName || `cloudora_${Date.now()}.clde3`),
    mimeType,
    parents: [folderId],
    ...(preGeneratedId ? { id: preGeneratedId } : {}),
  };
  const headers = {
    Authorization: `Bearer ${accessToken}`,
    'Content-Type': 'application/json; charset=UTF-8',
    'X-Upload-Content-Type': mimeType,
    ...(strictLength && Number(sizeBytes) > 0 ? { 'X-Upload-Content-Length': String(Number(sizeBytes)) } : {}),
    ...(origin ? { Origin: origin } : {}),
  };

  const resp = await fetchWithRetry(`${GOOGLE_DRIVE_UPLOAD}/files?uploadType=resumable&fields=id,size`, {
    method: 'POST',
    headers,
    body: JSON.stringify(metadata),
  });
  const sessionUri = resp.headers.get('location') || resp.headers.get('Location') || '';
  if (!resp.ok || !sessionUri) {
    const errText = await resp.text().catch(() => '');
    throw new Error(`Google Drive resumable init failed (${resp.status}): ${errText.slice(0, 200)}`);
  }

  return {
    accountId: accountDoc.id,
    driveFileId: preGeneratedId || '',
    sessionUri,
    accessToken,
    folderId,
  };
}

export async function mintDriveDownloadTicket(accountDoc, driveFileId) {
  const accessToken = await mintAccessTokenForAccount(accountDoc);
  return {
    provider: 'gdrive',
    accountId: accountDoc.id,
    email: accountDoc.email || '',
    driveFileId: String(driveFileId),
    accessToken,
    downloadUrl: `${GOOGLE_DRIVE_API}/files/${encodeURIComponent(String(driveFileId))}?alt=media&acknowledgeAbuse=true`,
  };
}

export async function deleteDriveFile(accountDoc, driveFileId) {
  if (!accountDoc || !driveFileId) return false;
  if (accountDoc.mock_access_token) return true;
  try {
    const accessToken = await mintAccessTokenForAccount(accountDoc);
    const resp = await fetchWithRetry(
      `${GOOGLE_DRIVE_API}/files/${encodeURIComponent(String(driveFileId))}`,
      {
        method: 'DELETE',
        headers: { Authorization: `Bearer ${accessToken}` },
      }
    );
    return resp.ok || resp.status === 404;
  } catch {
    return false;
  }
}

/**
 * Computes tracked Cloudora bytes per Google Drive account (Pinned Important,
 * LRU Auto-Cached, Thumbnail Packs, and Free Headroom).
 */
export async function getUserDrivePoolStats(userId) {
  const drivesCol = await col('google_drive_accounts');
  const cacheCol = await col('file_metadata_cache');
  const jobsCol = await col('delivery_jobs');

  const accounts = await drivesCol.find({ user_id: userId }).toArray();
  const sortedAccounts = [...accounts].sort((a, b) => Number(a.priority || 10) - Number(b.priority || 10));

  const cachedDocs = await cacheCol
    .find({
      user_id: userId,
      $or: [
        { drive_account_id: { $exists: true, $ne: '' } },
        { video_cache_account_id: { $exists: true, $ne: '' } },
      ],
    })
    .toArray();
  const activeJobs = await jobsCol
    .find({
      user_id: userId,
      provider: 'gdrive',
      status: { $in: ['WAITING_UPLOAD', 'UPLOADING_TO_STAGING', 'STAGED', 'WAITING_FOR_AGENT', 'AGENT_CONNECTED', 'DELIVERING', 'VERIFYING'] },
    })
    .toArray();

  const statsByAccount = sortedAccounts.map((acc) => {
    const accDocs = cachedDocs.filter((d) => d.drive_account_id === acc.id);
    const accVideoDocs = cachedDocs.filter(
      (d) => d.video_cache_account_id === acc.id || (d.drive_account_id === acc.id && d.drive_head_id)
    );
    const accJobs = activeJobs.filter((j) => j.drive_account_id === acc.id);
    let pinnedBytes = 0;
    let pinnedCount = 0;
    let lruBytes = 0;
    let lruCount = 0;
    let thumbPackBytes = 0;
    let videoCacheBytes = 0;
    let videoCacheCount = 0;

    for (const doc of accDocs) {
      const sz = Number(doc.drive_size || doc.size || 0);
      if (doc.is_thumb_pack) {
        thumbPackBytes += sz;
      } else if (doc.drive_file_id) {
        if (doc.pinned_important) {
          pinnedBytes += sz;
          pinnedCount += 1;
        } else {
          lruBytes += sz;
          lruCount += 1;
        }
      }
    }
    for (const vdoc of accVideoDocs) {
      if (vdoc.video_cache_file_id || vdoc.drive_head_id) {
        videoCacheBytes += Number(vdoc.video_cache_size || vdoc.b2_head_size || 0);
        videoCacheCount += 1;
      }
    }
    const stagingBytes = accJobs.reduce((sum, j) => sum + Number(j.encrypted_size || 0), 0);
    const limitBytes = Number(acc.limit_bytes || config.googleDrive.defaultLimitBytes);
    const reservedScratchBytes = Number(
      acc.reserved_scratch_bytes ?? config.googleDrive.defaultReservedScratchBytes
    );
    const trackedUsedBytes = pinnedBytes + lruBytes + thumbPackBytes + videoCacheBytes + stagingBytes;
    const softCeiling = Math.max(0, limitBytes - reservedScratchBytes);
    const freeUsableBytes = Math.max(0, softCeiling - trackedUsedBytes);
    const freeWithScratchBytes = Math.max(0, limitBytes - trackedUsedBytes);

    return {
      id: acc.id,
      email: acc.email || 'Google Drive',
      label: acc.label || acc.email || 'Google Drive',
      enabled: acc.enabled !== false,
      mode: acc.mode || 'lru_cache', // 'staging' | 'lru_cache' | 'important_only' | 'video_cache' | 'agent_retrieve' | 'emergency' | 'disabled'
      priority: Number(acc.priority ?? 10),
      status: acc.status || 'connected',
      limitBytes,
      reservedScratchBytes,
      pinnedBytes,
      pinnedCount,
      lruBytes,
      lruCount,
      thumbPackBytes,
      videoCacheBytes,
      videoCacheCount,
      stagingBytes,
      trackedUsedBytes,
      driveReportedUsedBytes: Number(acc.drive_reported_used_bytes || 0),
      freeUsableBytes,
      freeWithScratchBytes,
      lastQuotaCheckAt: acc.last_quota_check_at || null,
      lastError: acc.last_error || null,
      _doc: acc,
    };
  });

  return {
    accounts: statsByAccount,
    totalLimitBytes: statsByAccount.filter((a) => a.enabled).reduce((s, a) => s + a.limitBytes, 0),
    totalPinnedBytes: statsByAccount.reduce((s, a) => s + a.pinnedBytes, 0),
    totalLruBytes: statsByAccount.reduce((s, a) => s + a.lruBytes, 0),
    totalFreeBytes: statsByAccount.filter((a) => a.enabled).reduce((s, a) => s + a.freeUsableBytes, 0),
  };
}

/**
 * Evicts the least-recently-used NON-pinned files that are already safely stored
 * on the Agent phone (`on_agent === true`) until `bytesNeeded` fits in the target Drive account.
 */
export async function evictOldestDriveObjects(userId, accountStat, bytesNeeded, { allowScratchZone = false } = {}) {
  const targetFree = allowScratchZone ? accountStat.freeWithScratchBytes : accountStat.freeUsableBytes;
  if (targetFree >= bytesNeeded) {
    return { freedBytes: 0, evictedCount: 0, remainingFree: targetFree };
  }

  const deficit = bytesNeeded - targetFree;
  // When dedicated agent_retrieve fills up, clear 30-35% (33%) of that cloud service's capacity via LRU
  const retrieveClearPercentBytes =
    accountStat.mode === 'agent_retrieve' ? Math.floor(Number(accountStat.limitBytes || 0) * 0.33) : 0;
  const clearGoal = Math.max(deficit, retrieveClearPercentBytes);
  const cacheCol = await col('file_metadata_cache');
  const candidates = await cacheCol
    .find({
      user_id: userId,
      $or: [
        { drive_account_id: accountStat.id, on_agent: { $ne: false } },
        { video_cache_account_id: accountStat.id },
      ],
    })
    .toArray();

  const evictItems = [];
  for (const d of candidates) {
    if (d.pinned_important || d.is_thumb_pack) continue;
    if (d.drive_account_id === accountStat.id && d.drive_file_id && d.on_agent !== false) {
      evictItems.push({
        kind: 'full',
        doc: d,
        driveFileId: d.drive_file_id,
        bytes: Number(d.drive_size || d.size || 0),
        ts: new Date(d.drive_last_accessed_at || d.cached_at || 0).getTime(),
      });
    }
    const vcId = d.video_cache_file_id || d.drive_head_id;
    const vcAcc = d.video_cache_account_id || d.drive_account_id;
    if (vcId && vcAcc === accountStat.id) {
      evictItems.push({
        kind: 'video_cache',
        doc: d,
        driveFileId: vcId,
        bytes: Number(d.video_cache_size || d.b2_head_size || 0),
        ts: new Date(d.video_cache_last_accessed_at || d.cached_at || 0).getTime(),
      });
    }
  }
  evictItems.sort((a, b) => a.ts - b.ts);

  let freedBytes = 0;
  let evictedCount = 0;
  for (const item of evictItems) {
    if (freedBytes >= clearGoal) break;
    const ok = await deleteDriveFile(accountStat._doc, item.driveFileId);
    if (!ok) continue;

    if (item.kind === 'video_cache') {
      await cacheCol.updateOne(
        { id: item.doc.id },
        {
          $unset: {
            video_cache_provider: '',
            video_cache_account_id: '',
            video_cache_file_id: '',
            video_cache_key: '',
            video_cache_size: '',
            video_cache_chunks: '',
            video_cache_tail_index: '',
            video_cache_is_preview: '',
            video_cache_is_partial_preview: '',
            video_cache_last_accessed_at: '',
            drive_head_id: '',
          },
          $set: {
            storage_backend:
              item.doc.drive_file_id || item.doc.cloud_cache_key || item.doc.filebase_object_key
                ? 'hybrid'
                : 'agent',
            catalog_bumped_at: new Date(),
          },
        }
      );
    } else {
      await cacheCol.updateOne(
        { id: item.doc.id },
        {
          $unset: {
            drive_account_id: '',
            drive_file_id: '',
            drive_size: '',
            drive_last_accessed_at: '',
          },
          $set: {
            storage_backend:
              item.doc.video_cache_file_id || item.doc.b2_head_key || item.doc.cloud_cache_key
                ? 'hybrid'
                : 'agent',
            catalog_bumped_at: new Date(),
          },
        }
      );
    }
    freedBytes += item.bytes;
    evictedCount += 1;
  }

  return {
    freedBytes,
    evictedCount,
    remainingFree: targetFree + freedBytes,
  };
}

async function analyzeDrivePoolForWrite(
  userId,
  bytesNeeded,
  { purpose = 'staging', allowScratchZone = false, preferAccountId = '', allowStagingFallback = false } = {}
) {
  const pool = await getUserDrivePoolStats(userId);
  const size = Math.max(0, Number(bytesNeeded) || 0);
  const hasDedicatedImportant = pool.accounts.some(
    (acc) => acc.enabled && acc.mode === 'important_only' && acc.status !== 'reauth_required'
  );
  const hasDedicatedAgentRetrieve = pool.accounts.some(
    (acc) => acc.enabled && acc.mode === 'agent_retrieve'
  );

  const filterForModeList = (modes) =>
    pool.accounts.filter((acc) => {
      if (!acc.enabled || acc.mode === 'disabled') return false;
      if (acc.status === 'reauth_required') return false;
      return modes.includes(acc.mode);
    });

  let eligible;
  if (purpose === 'important') {
    eligible = filterForModeList(hasDedicatedImportant ? ['important_only'] : ['lru_cache']);
  } else if (purpose === 'agent_retrieve') {
    if (hasDedicatedAgentRetrieve) {
      eligible = filterForModeList(['agent_retrieve']);
    } else {
      const lruList = filterForModeList(['lru_cache']);
      eligible = allowStagingFallback ? [...lruList, ...filterForModeList(['staging'])] : lruList;
    }
  } else if (purpose === 'cache') {
    const lruList = filterForModeList(['lru_cache']);
    eligible = allowStagingFallback ? [...lruList, ...filterForModeList(['staging'])] : lruList;
  } else if (purpose === 'video_cache') {
    eligible = filterForModeList(['video_cache']);
  } else if (purpose === 'staging') {
    eligible = filterForModeList(['staging', 'lru_cache']);
  } else if (purpose === 'thumbnails') {
    const primary = filterForModeList(['lru_cache', 'staging']);
    eligible = primary.length > 0 ? primary : filterForModeList(['agent_retrieve', 'important_only', 'video_cache']);
  } else if (purpose === 'scratch') {
    eligible = filterForModeList(['lru_cache', 'staging']);
  } else {
    eligible = filterForModeList(['staging', 'lru_cache']);
  }

  if (eligible.length === 0) {
    return {
      ok: false,
      ordered: [],
      lruOrdered: [],
      size,
      reason:
        purpose === 'important' && hasDedicatedImportant
          ? 'No enabled Google Drive account in the Important role is available'
          : purpose === 'agent_retrieve' && hasDedicatedAgentRetrieve
          ? 'No enabled Google Drive account in the Agent Retrieve role is available'
          : 'No enabled Google Drive accounts available for this role',
    };
  }

  const roleOrder = (mode) => {
    if (purpose === 'thumbnails') return mode === 'lru_cache' ? 0 : mode === 'staging' ? 1 : 2;
    if (purpose === 'agent_retrieve') return mode === 'agent_retrieve' ? 0 : mode === 'lru_cache' ? 1 : 2;
    if (purpose === 'cache' && allowStagingFallback) return mode === 'lru_cache' ? 0 : 1;
    return 0;
  };
  const ordered = [...eligible].sort((a, b) => {
    if (preferAccountId && a.id === preferAccountId) return -1;
    if (preferAccountId && b.id === preferAccountId) return 1;
    const rDiff = roleOrder(a.mode) - roleOrder(b.mode);
    if (rDiff !== 0) return rDiff;
    const pDiff = a.priority - b.priority;
    if (pDiff !== 0) return pDiff;
    return b.freeUsableBytes - a.freeUsableBytes;
  });

  // Pass 1: Account already has space without needing eviction
  for (const acc of ordered) {
    const avail = allowScratchZone ? acc.freeWithScratchBytes : acc.freeUsableBytes;
    if (avail >= size) {
      return { ok: true, immediateAccount: acc, ordered, lruOrdered: [], size };
    }
  }

  // Pass 2: True-LRU across ALL eligible Drive accounts (pick the account with the globally oldest evictable files first)
  const cacheCol = await col('file_metadata_cache');
  const poolDocs = await cacheCol
    .find({
      user_id: userId,
      $or: [
        { drive_account_id: { $in: ordered.map((a) => a.id) }, on_agent: { $ne: false } },
        { video_cache_account_id: { $in: ordered.map((a) => a.id) } },
      ],
    })
    .toArray();

  const evictMetaByAcc = new Map();
  for (const acc of ordered) {
    evictMetaByAcc.set(acc.id, { evictableBytes: 0, oldestTs: Number.POSITIVE_INFINITY });
  }
  for (const doc of poolDocs) {
    if (doc.pinned_important || doc.is_thumb_pack) continue;
    if (doc.drive_file_id && doc.on_agent !== false) {
      const entry = evictMetaByAcc.get(doc.drive_account_id);
      if (entry) {
        entry.evictableBytes += Number(doc.drive_size || doc.size || 0);
        const ts = new Date(doc.drive_last_accessed_at || doc.cached_at || 0).getTime();
        if (ts < entry.oldestTs) entry.oldestTs = ts;
      }
    }
    const vcId = doc.video_cache_file_id || doc.drive_head_id;
    const vcAcc = doc.video_cache_account_id || doc.drive_account_id;
    if (vcId && vcAcc) {
      const entry = evictMetaByAcc.get(vcAcc);
      if (entry) {
        entry.evictableBytes += Number(doc.video_cache_size || doc.b2_head_size || 0);
        const ts = new Date(doc.video_cache_last_accessed_at || doc.cached_at || 0).getTime();
        if (ts < entry.oldestTs) entry.oldestTs = ts;
      }
    }
  }

  const lruOrdered = [...ordered]
    .filter((acc) => {
      const avail = allowScratchZone ? acc.freeWithScratchBytes : acc.freeUsableBytes;
      const meta = evictMetaByAcc.get(acc.id) || { evictableBytes: 0 };
      return avail + meta.evictableBytes >= size && meta.evictableBytes > 0;
    })
    .sort((a, b) => {
      const ta = evictMetaByAcc.get(a.id)?.oldestTs ?? Number.POSITIVE_INFINITY;
      const tb = evictMetaByAcc.get(b.id)?.oldestTs ?? Number.POSITIVE_INFINITY;
      if (ta !== tb) return ta - tb;
      return a.priority - b.priority;
    });

  return {
    ok: lruOrdered.length > 0,
    immediateAccount: null,
    ordered,
    lruOrdered,
    size,
    reason: 'Google Drive pool is full of protected Important/pending files; add another Google account or unpin old files',
  };
}

/**
 * Non-mutating readiness check: reports whether ANY eligible Google Drive account
 * can currently store `bytesNeeded` (with free headroom or LRU eviction), without evicting files.
 */
export async function canPickDriveAccountForWrite(userId, bytesNeeded, options = {}) {
  const analysis = await analyzeDrivePoolForWrite(userId, bytesNeeded, options);
  return Boolean(analysis.immediateAccount || analysis.lruOrdered.length > 0);
}

/**
 * Selects the best Google Drive account for storing or temporarily staging `bytesNeeded`.
 * Tries accounts with free headroom first; then triggers Important-protected LRU eviction.
 */
export async function pickDriveAccountForWrite(
  userId,
  bytesNeeded,
  { purpose = 'staging', allowScratchZone = false, preferAccountId = '', allowStagingFallback = false } = {}
) {
  const analysis = await analyzeDrivePoolForWrite(userId, bytesNeeded, {
    purpose,
    allowScratchZone,
    preferAccountId,
    allowStagingFallback,
  });
  if (analysis.immediateAccount) {
    return { ok: true, account: analysis.immediateAccount, evictedCount: 0, freedBytes: 0 };
  }
  if (analysis.lruOrdered.length === 0) {
    return { ok: false, reason: analysis.reason };
  }

  for (const acc of analysis.lruOrdered) {
    const ev = await evictOldestDriveObjects(userId, acc, analysis.size, { allowScratchZone });
    if (ev.remainingFree >= analysis.size) {
      return {
        ok: true,
        account: acc,
        evictedCount: ev.evictedCount,
        freedBytes: ev.freedBytes,
      };
    }
  }

  return {
    ok: false,
    reason: 'Google Drive pool is full of protected Important/pending files; add another Google account or unpin old files',
  };
}

export async function connectDriveAccountWithTokens({
  userId,
  email = '',
  label = '',
  refreshToken,
  clientId = '',
  clientSecret = '',
  mode = 'lru_cache',
  limitBytes = config.googleDrive.defaultLimitBytes,
  reservedScratchBytes = config.googleDrive.defaultReservedScratchBytes,
  mockAccessToken = '',
}) {
  const drivesCol = await col('google_drive_accounts');
  const cleanEmail = String(email || '').trim();
  const existing = cleanEmail
    ? await drivesCol.findOne({ user_id: userId, email: cleanEmail })
    : null;

  const accountId = existing?.id || `gdrive_${crypto.randomBytes(8).toString('hex')}`;
  const existingCount = await drivesCol.countDocuments({ user_id: userId });
  const now = new Date();

  const doc = {
    id: accountId,
    user_id: userId,
    email: cleanEmail || existing?.email || 'Google Drive',
    label: String(label || cleanEmail || existing?.label || `Google Drive #${existingCount + 1}`),
    encrypted_refresh_token: refreshToken ? sealSecret(refreshToken) : existing?.encrypted_refresh_token || '',
    ...(clientId ? { sealed_client_id: sealSecret(clientId) } : {}),
    ...(clientSecret ? { sealed_client_secret: sealSecret(clientSecret) } : {}),
    ...(mockAccessToken ? { mock_access_token: mockAccessToken } : {}),
    enabled: true,
    mode: ['staging', 'lru_cache', 'important_only', 'video_cache', 'agent_retrieve', 'emergency', 'disabled'].includes(mode) ? mode : 'lru_cache',
    priority: existing?.priority ?? existingCount + 1,
    limit_bytes: Number(limitBytes || config.googleDrive.defaultLimitBytes),
    reserved_scratch_bytes: Number(reservedScratchBytes ?? config.googleDrive.defaultReservedScratchBytes),
    root_folder_id: existing?.root_folder_id || '',
    status: 'connected',
    last_error: null,
    created_at: existing?.created_at || now,
    updated_at: now,
  };

  await drivesCol.updateOne({ id: accountId }, { $set: doc }, { upsert: true });
  accessTokenCache.delete(accountId);
  return doc;
}

const DEFAULT_AGENT_RETRIEVE_TTL_MS =
  Math.max(30, Number(process.env.AGENT_RETRIEVE_TTL_DAYS || 60)) * 24 * 60 * 60 * 1000;

/**
 * Deletes untouched (1-2 months, default 60 days) non-pinned files inside 'agent_retrieve'
 * Google Drive accounts when their phone original still exists (`on_agent !== false`).
 */
export async function pruneUntouchedAgentRetrieveDriveObjects(maxAgeMs = DEFAULT_AGENT_RETRIEVE_TTL_MS) {
  const drivesCol = await col('google_drive_accounts');
  const cacheCol = await col('file_metadata_cache');
  const accounts = await drivesCol.find({ mode: 'agent_retrieve' }).toArray();
  if (accounts.length === 0) return { deletedCount: 0, freedBytes: 0 };

  const accById = new Map(accounts.map((a) => [a.id, a]));
  const accIds = accounts.map((a) => a.id);
  const cutoffMs = Date.now() - Math.max(1, Number(maxAgeMs) || DEFAULT_AGENT_RETRIEVE_TTL_MS);

  const docs = await cacheCol
    .find({
      drive_account_id: { $in: accIds },
      drive_file_id: { $exists: true, $ne: '' },
      pinned_important: { $ne: true },
      is_thumb_pack: { $ne: true },
      on_agent: { $ne: false },
    })
    .toArray();

  let deletedCount = 0;
  let freedBytes = 0;
  for (const doc of docs) {
    const lastTouch = new Date(
      doc.drive_last_accessed_at || doc.cached_at || doc.updated_at || doc.created_at || 0
    ).getTime();
    if (!Number.isFinite(lastTouch) || lastTouch >= cutoffMs) continue;
    const acc = accById.get(doc.drive_account_id);
    if (!acc) continue;
    const ok = await deleteDriveFile(acc, doc.drive_file_id);
    if (!ok) continue;

    await cacheCol.updateOne(
      { id: doc.id },
      {
        $unset: {
          drive_account_id: '',
          drive_file_id: '',
          drive_size: '',
          drive_last_accessed_at: '',
        },
        $set: {
          storage_backend:
            doc.video_cache_file_id || doc.b2_head_key || doc.cloud_cache_key ? 'hybrid' : 'agent',
          catalog_bumped_at: new Date(),
        },
      }
    );
    deletedCount += 1;
    freedBytes += Number(doc.drive_size || doc.size || 0);
  }
  return { deletedCount, freedBytes };
}
