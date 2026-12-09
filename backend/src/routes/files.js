import crypto from "crypto";
import { Router } from "express";
import { col } from "../db/mongo.js";
import { requireAuth, requireAuthOrAgentDevice } from "../middleware/auth.js";
import { deleteB2Object } from "../services/b2Storage.js";
import { FilebaseStorageProvider } from "../services/storage/FilebaseStorageProvider.js";
import {
  deleteDriveFile,
  initiateDriveResumableUpload,
  mintDriveDownloadTicket,
  pickDriveAccountForWrite,
} from "../services/storage/GoogleDrivePoolProvider.js";
import {
  evictOldestS3CacheObjects,
  getProviderInstanceForUser,
  isDocInCloudLruStorage,
  isDocInDedicatedImportantStorage,
  selectCloudTargetForPurpose,
} from "../services/storage/StorageProviderRouter.js";
import { logAudit } from "../utils/audit.js";
import { recordFlowLog } from "../services/flowLogger.js";
import { recordActivityEvent } from "../services/intelligence/activityService.js";
import {
  extractDateBuckets,
  inferMediaKind,
  invalidateUserPhotoCaches,
  sanitizeCaptureDate,
} from "../services/photosService.js";
import {
  buildStageFlightKey,
  isDeviceConnected,
  runSingleFlightStage,
  sendDeviceRpc,
  setOnDemandStageOutcome,
} from "../ws/agentHub.js";
import { broadcastToUser } from "../ws/clientHub.js";
import { MSG } from "../ws/protocol.js";

const router = Router();
const thumbCache = new Map();
const MAX_THUMB_CACHE = 400;

// Bounded LRU + single-flight cache of E2EE ciphertext thumb-pack blobs (never plaintext!)
const thumbPackCache = new Map();
const thumbPackInflight = new Map();
let thumbPackCacheBytes = 0;
const MAX_THUMB_PACK_CACHE_BYTES = 64 * 1024 * 1024; // 64 MiB

function putThumbPackCache(key, buf) {
  if (!Buffer.isBuffer(buf) || buf.length === 0 || buf.length > 16 * 1024 * 1024) return;
  const existing = thumbPackCache.get(key);
  if (existing) {
    thumbPackCacheBytes -= existing.length;
    thumbPackCache.delete(key);
  }
  thumbPackCache.set(key, buf);
  thumbPackCacheBytes += buf.length;
  while (thumbPackCacheBytes > MAX_THUMB_PACK_CACHE_BYTES && thumbPackCache.size > 0) {
    const oldestKey = thumbPackCache.keys().next().value;
    if (!oldestKey) break;
    const oldBuf = thumbPackCache.get(oldestKey);
    thumbPackCache.delete(oldestKey);
    if (oldBuf) thumbPackCacheBytes -= oldBuf.length;
  }
}

function putThumbCache(key, data) {
  if (thumbCache.has(key)) thumbCache.delete(key);
  thumbCache.set(key, data);
  if (thumbCache.size > MAX_THUMB_CACHE) {
    const oldest = thumbCache.keys().next().value;
    if (oldest) thumbCache.delete(oldest);
  }
}

async function assertDeviceOwnership(deviceId, userId) {
  const devicesCol = await col("devices");
  const dev = await devicesCol.findOne({ id: deviceId, user_id: userId });
  if (!dev) {
    const err = new Error("Device not found");
    err.status = 404;
    throw err;
  }
  if (dev.status === "revoked") {
    const err = new Error("Device is revoked");
    err.status = 403;
    throw err;
  }
  return dev;
}

export function mapCacheRowToDto(r, online) {
  return {
    entryId: r.entry_id || r.relative_path || r.id,
    deviceId: r.device_id,
    parentId: r.parent_id || "root",
    volumeKey: r.volume_key,
    isDir: Boolean(r.is_dir),
    size: Number(r.size || 0),
    modifiedAt: r.modified_at,
    encryptionVersion: r.encryption_version || "legacy",
    storageBackend: r.storage_backend || "agent",
    chunkSize: Number(r.chunk_size || 0),
    plainSize: Number(r.plain_size || r.size || 0),
    keyVersion: Number(r.key_version || 1),
    wrappedFek: r.wrapped_fek || null,
    keyWrapNonce: r.key_wrap_nonce || null,
    vaultId: r.vault_id || null,
    vaultKeyVersion: r.vault_key_version ? Number(r.vault_key_version) : Number(r.key_version || 1),
    frameSize: r.frame_size ? Number(r.frame_size) : null,
    integrityHash: r.integrity_hash || null,
    streamHeader: r.stream_header || null,
    encryptedMeta: r.encrypted_meta || null,
    pinnedImportant: Boolean(r.pinned_important),
    onAgent: r.on_agent !== undefined ? Boolean(r.on_agent) : r.storage_backend !== "staged",
    inDrive: Boolean(r.drive_file_id && r.storage_backend !== "staged"),
    inCloudCache: Boolean((r.drive_file_id && r.storage_backend !== "staged") || r.cloud_cache_key || r.filebase_object_key),
    cloudCacheProvider: r.cloud_cache_provider || (r.filebase_object_key ? "filebase" : null),
    videoCacheProvider: r.video_cache_provider || (r.b2_head_key ? "b2_emergency" : null),
    hasVideoCache: Boolean(r.video_cache_file_id || r.drive_head_id || r.video_cache_key || r.b2_head_key),
    driveFileId: r.drive_file_id || null,
    driveAccountId: r.drive_account_id || null,
    driveHeadId: r.drive_head_id || r.video_cache_file_id || null,
    thumbInDrive: Boolean(r.drive_thumb_id || r.thumb_pack_drive_id),
    thumbPackDriveId: r.thumb_pack_drive_id || null,
    driveThumbAccountId: r.drive_thumb_account_id || r.drive_account_id || null,
    thumbOffset: r.thumb_offset !== undefined && r.thumb_offset !== null ? Number(r.thumb_offset) : null,
    thumbLength: r.thumb_length !== undefined && r.thumb_length !== null ? Number(r.thumb_length) : null,
    updatedAt: r.updated_at || r.cached_at || r.modified_at || null,
    mediaKind: inferMediaKind(r),
    takenAt: r.taken_at || r.modified_at || r.cached_at || null,
    uploadedAt: r.uploaded_at || r.cached_at || r.modified_at || null,
    isFavorite: Boolean(r.is_favorite),
    isArchived: Boolean(r.is_archived),
    isDeleted: Boolean(r.is_deleted),
    isScreenshot: Boolean(r.is_screenshot),
    width: r.width ? Number(r.width) : undefined,
    height: r.height ? Number(r.height) : undefined,
    durationMs: r.duration_ms ? Number(r.duration_ms) : undefined,
    // Legacy read-only fallback fields (never populated for e2ee-v1 entries)
    name: r.encryption_version === "e2ee-v1" ? undefined : r.name,
    relativePath: r.encryption_version === "e2ee-v1" ? undefined : r.relative_path,
    mimeCategory: r.encryption_version === "e2ee-v1" ? undefined : r.mime_category,
    available:
      online ||
      r.storage_backend === "staged" ||
      r.storage_backend === "b2" ||
      r.storage_backend === "hybrid" ||
      Boolean(r.drive_file_id || r.drive_head_id || r.video_cache_file_id || r.cloud_cache_key || r.filebase_object_key || r.video_cache_key || r.b2_head_key),
  };
}

// List opaque E2EE metadata entries for a device/volume (server never sees plaintext names/paths)
router.get("/list", requireAuth, async (req, res) => {
  try {
    const {
      deviceId,
      volumeKey = "internal",
      parentId = "root",
      legacyPath = "",
      recursive = "false",
      page = "1",
      pageSize = "200",
      forceRefresh = "false",
      sinceCatalogVersion = "",
    } = req.query;

    if (!deviceId || !["internal", "microsd"].includes(String(volumeKey))) {
      return res.status(400).json({
        error: "Valid deviceId and volumeKey (internal|microsd) are required",
      });
    }

    const dev = await assertDeviceOwnership(String(deviceId), req.session.userId);
    const online = isDeviceConnected(String(deviceId));
    const isRecursive = String(recursive) === "true";
    const pageNum = Math.max(1, Number(page) || 1);
    const limitNum = Math.min(500, Math.max(1, Number(pageSize) || 200));
    const catalogVersion = Number(dev.catalog_version || 1);
    if (sinceCatalogVersion && Number(sinceCatalogVersion) === catalogVersion) {
      return res.json({
        unchanged: true,
        catalogVersion,
        stale: !online,
        deviceOnline: online,
        entries: [],
      });
    }
    const etag = `W/"${deviceId}:${volumeKey}:${parentId}:${legacyPath}:${isRecursive}:${pageNum}:${limitNum}:${catalogVersion}"`;

    if (String(forceRefresh) !== "true" && req.headers["if-none-match"] === etag) {
      return res.status(304).end();
    }
    res.set("ETag", etag);
    res.set("Cache-Control", "private, max-age=0, must-revalidate");

    const cacheCol = await col("file_metadata_cache");
    const filter = isRecursive
      ? { device_id: String(deviceId), volume_key: String(volumeKey) }
      : {
          device_id: String(deviceId),
          volume_key: String(volumeKey),
          $or: [
            { parent_id: String(parentId) },
            ...(String(parentId) === "root"
              ? [{ parent_path: "" }]
              : legacyPath
              ? [{ parent_path: String(legacyPath) }]
              : []),
          ],
        };

    const startIdx = (pageNum - 1) * limitNum;
    const rows = await cacheCol
      .find(filter)
      .sort({ is_dir: -1, modified_at: -1 })
      .skip(startIdx)
      .limit(limitNum + 1)
      .toArray();
    const hasMore = rows.length > limitNum;
    const paged = (hasMore ? rows.slice(0, limitNum) : rows).map((r) => mapCacheRowToDto(r, online));

    return res.json({
      stale: !online,
      fromCache: true,
      deviceOnline: online,
      catalogVersion,
      volumeKey: String(volumeKey),
      parentId: String(parentId),
      recursive: isRecursive,
      entries: paged,
      hasMore,
      volumeStatus: online ? "writable" : "offline",
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Failed to list files" });
  }
});

// Mint direct Google Drive upload session for encrypted thumbnails or thumbnail packs (keeps MongoDB zero-blob)
router.post("/thumbnail/ticket", requireAuthOrAgentDevice, async (req, res) => {
  try {
    const {
      deviceId,
      volumeKey = "internal",
      fileName = `thumb_pack_${Date.now()}.cldt`,
      encryptedSize = 256 * 1024,
    } = req.body || {};
    if (!deviceId) {
      return res.status(400).json({ error: "deviceId is required" });
    }
    if (req.authDeviceId && req.authDeviceId !== String(deviceId)) {
      return res.status(403).json({ error: "Device mismatch" });
    }
    await assertDeviceOwnership(String(deviceId), req.authUserId);

    // Keep ALL thumbnails (USB, Android Client, Web) consolidated in ONE sticky Google Drive account
    const usageCol = await col("storage_provider_usage");
    const cacheCol = await col("file_metadata_cache");
    const thumbHomeKey = `thumbs:home:${req.authUserId}`;
    const thumbHomeDoc = await usageCol.findOne({ id: thumbHomeKey });
    let preferredThumbAccountId = thumbHomeDoc?.drive_account_id ? String(thumbHomeDoc.drive_account_id) : "";
    if (!preferredThumbAccountId) {
      const existingThumbDoc = await cacheCol.findOne(
        { user_id: req.authUserId, drive_thumb_account_id: { $exists: true, $ne: "" } },
        { projection: { drive_thumb_account_id: 1 } }
      );
      if (existingThumbDoc?.drive_thumb_account_id) {
        preferredThumbAccountId = String(existingThumbDoc.drive_thumb_account_id);
      }
    }

    const pick = await pickDriveAccountForWrite(req.authUserId, Number(encryptedSize || 256 * 1024), {
      purpose: "thumbnails",
      allowScratchZone: true,
      preferAccountId: preferredThumbAccountId,
    });
    if (!pick.ok) {
      return res.json({ provider: "mongo", reason: pick.reason || "No Google Drive connected" });
    }
    if (pick.account?.id && pick.account.id !== preferredThumbAccountId) {
      await usageCol
        .updateOne(
          { id: thumbHomeKey },
          {
            $set: {
              id: thumbHomeKey,
              user_id: req.authUserId,
              drive_account_id: pick.account.id,
              updated_at: new Date(),
            },
          },
          { upsert: true }
        )
        .catch(() => {});
    }

    const session = await initiateDriveResumableUpload({
      accountDoc: pick.account._doc,
      fileName: String(fileName),
      sizeBytes: Number(encryptedSize || 0),
      mimeType: "application/octet-stream",
      origin: String(req.headers.origin || ""),
      folderType: "thumbnails",
    });
    return res.status(201).json({
      provider: "gdrive",
      volumeKey: String(volumeKey),
      accountId: session.accountId,
      driveFileId: session.driveFileId,
      sessionUri: session.sessionUri,
      accessToken: session.accessToken,
      folderId: session.folderId,
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Failed to mint thumbnail upload ticket" });
  }
});

// Upload encrypted thumbnail pointer (Google Drive) OR fallback ciphertext (Mongo when Drive unconfigured)
router.post("/thumbnail", requireAuthOrAgentDevice, async (req, res) => {
  try {
    const {
      deviceId,
      volumeKey = "internal",
      entryId = "",
      encryptedThumb = "",
      driveAccountId = "",
      driveThumbId = "",
      thumbPackDriveId = "",
      thumbOffset = 0,
      thumbLength = 0,
      packSize = 0,
      packItems = null,
      thumbItems = null,
    } = req.body || {};
    if (!deviceId) {
      return res.status(400).json({ error: "deviceId is required" });
    }
    if (req.authDeviceId && req.authDeviceId !== String(deviceId)) {
      return res.status(403).json({ error: "Device mismatch" });
    }
    await assertDeviceOwnership(String(deviceId), req.authUserId);

    // 1. Packed Google Drive thumbnail sprite commit (100k-file scale; 0 blob bytes in MongoDB)
    if (Array.isArray(packItems) && driveAccountId && thumbPackDriveId) {
      const drivesCol = await col("google_drive_accounts");
      const account = await drivesCol.findOne({ id: String(driveAccountId), user_id: req.authUserId });
      if (
        !account ||
        account.enabled === false ||
        account.status === "reauth_required" ||
        account.mode !== "lru_cache"
      ) {
        return res.status(503).json({ error: "Google Drive is disabled or not assigned the LRU cache role" });
      }
      const cacheCol = await col("file_metadata_cache");
      const now = new Date();
      const ops = [];
      for (const item of packItems.slice(0, 1000)) {
        const eid = String(item?.entryId || "").trim();
        if (!eid) continue;
        ops.push({
          updateOne: {
            filter: { id: `${deviceId}:${volumeKey}:${eid}` },
            update: {
              $set: {
                drive_thumb_account_id: String(driveAccountId),
                thumb_pack_drive_id: String(thumbPackDriveId),
                thumb_offset: Number(item.offset || 0),
                thumb_length: Number(item.length || 0),
                thumb_updated_at: now,
                updated_at: now,
              },
            },
          },
        });
      }
      if (ops.length > 0) {
        await cacheCol.bulkWrite(ops, { ordered: false });
      }
      if (Number(packSize) > 0) {
        await cacheCol.updateOne(
          { id: `${deviceId}:${volumeKey}:__thumbpack:${thumbPackDriveId}` },
          {
            $set: {
              id: `${deviceId}:${volumeKey}:__thumbpack:${thumbPackDriveId}`,
              user_id: req.authUserId,
              device_id: String(deviceId),
              volume_key: String(volumeKey),
              entry_id: `__thumbpack:${thumbPackDriveId}`,
              parent_id: "__system",
              is_dir: false,
              is_thumb_pack: true,
              drive_account_id: String(driveAccountId),
              drive_file_id: String(thumbPackDriveId),
              drive_size: Number(packSize),
              pinned_important: true,
              cached_at: now,
            },
          },
          { upsert: true }
        );
      }
      await invalidateUserPhotoCaches(req.authUserId).catch(() => {});
      const devicesCol = await col("devices");
      await devicesCol.updateOne({ id: String(deviceId) }, { $inc: { catalog_version: 1 } }).catch(() => {});
      return res.status(201).json({ ok: true, provider: "gdrive", count: ops.length });
    }

    // 2. Single Drive thumbnail pointer
    if (entryId && driveAccountId && (driveThumbId || thumbPackDriveId)) {
      const cacheCol = await col("file_metadata_cache");
      const now = new Date();
      const upd = await cacheCol.updateOne(
        { id: `${deviceId}:${volumeKey}:${entryId}` },
        {
          $set: {
            drive_thumb_account_id: String(driveAccountId),
            ...(driveThumbId ? { drive_thumb_id: String(driveThumbId) } : {}),
            ...(thumbPackDriveId ? { thumb_pack_drive_id: String(thumbPackDriveId) } : {}),
            thumb_offset: Number(thumbOffset || 0),
            thumb_length: Number(thumbLength || 0),
            thumb_updated_at: now,
            updated_at: now,
          },
        }
      );
      if (upd.matchedCount > 0 || !encryptedThumb) {
        return res.status(201).json({ ok: true, provider: "gdrive" });
      }
    }

    // 3. Batch encrypted thumbnail fallback (Mongo when Google Drive isn't linked; 1 request per batch)
    if (Array.isArray(thumbItems) && thumbItems.length > 0) {
      const thumbsCol = await col("file_thumbnails");
      const now = new Date();
      const ops = [];
      for (const t of thumbItems.slice(0, 1000)) {
        const eid = String(t?.entryId || "").trim();
        const encT = String(t?.encryptedThumb || "").trim();
        if (!eid || !encT) continue;
        const cKey = `${deviceId}:${volumeKey}:${eid}`;
        putThumbCache(cKey, encT);
        ops.push({
          updateOne: {
            filter: { id: cKey },
            update: {
              $set: {
                id: cKey,
                device_id: String(deviceId),
                volume_key: String(volumeKey),
                entry_id: eid,
                encrypted_thumb: encT,
                encryption_version: "e2ee-v2",
                updated_at: now,
              },
            },
            upsert: true,
          },
        });
      }
      if (ops.length > 0) {
        await thumbsCol.bulkWrite(ops, { ordered: false });
      }
      return res.status(201).json({ ok: true, provider: "mongo", count: ops.length });
    }

    // 4. Single encrypted thumbnail fallback (Mongo when Google Drive isn't linked)
    if (!entryId || !encryptedThumb) {
      return res.status(400).json({ error: "entryId and encryptedThumb (or Drive thumbnail coordinates) are required" });
    }
    const cacheKey = `${deviceId}:${volumeKey}:${entryId}`;
    putThumbCache(cacheKey, String(encryptedThumb));

    const thumbsCol = await col("file_thumbnails");
    await thumbsCol.updateOne(
      { id: cacheKey },
      {
        $set: {
          id: cacheKey,
          device_id: String(deviceId),
          volume_key: String(volumeKey),
          entry_id: String(entryId),
          encrypted_thumb: String(encryptedThumb),
          encryption_version: "e2ee-v2",
          updated_at: new Date(),
        },
      },
      { upsert: true }
    );
    return res.status(201).json({ ok: true, provider: "mongo" });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Failed to store encrypted thumbnail" });
  }
});

// Fetch encrypted thumbnail ciphertext (or legacy thumbnail by path for pre-E2EE files)
router.get("/thumbnail", requireAuth, async (req, res) => {
  try {
    const { deviceId, volumeKey = "internal", entryId, path: legacyPath } = req.query;
    if (!deviceId || !["internal", "microsd"].includes(String(volumeKey)) || (!entryId && !legacyPath)) {
      return res.status(400).json({ error: "deviceId, volumeKey, and entryId (or path) are required" });
    }
    await assertDeviceOwnership(String(deviceId), req.session.userId);

    // Legacy pre-E2EE thumbnail path
    if (!entryId && legacyPath) {
      const cleanPath = String(legacyPath).replace(/^\/+/, "");
      if (cleanPath.includes("..") || cleanPath.includes("\0")) {
        return res.status(400).json({ error: "Invalid path" });
      }
      const legKey = `${deviceId}:${volumeKey}:${cleanPath}`;
      const cachedLeg = thumbCache.get(legKey);
      if (Buffer.isBuffer(cachedLeg)) {
        res.set("Cache-Control", "private, max-age=86400");
        return res.type("image/jpeg").send(cachedLeg);
      }
      const thumbsCol = await col("file_thumbnails");
      const dbLeg = await thumbsCol.findOne({ id: legKey });
      if (dbLeg?.data_base64) {
        const buf = Buffer.from(dbLeg.data_base64, "base64");
        putThumbCache(legKey, buf);
        res.set("Cache-Control", "private, max-age=86400");
        return res.type(dbLeg.mime_type || "image/jpeg").send(buf);
      }
      if (!isDeviceConnected(String(deviceId))) {
        return res.status(503).json({ error: "Device is offline" });
      }
      const rpcRes = await sendDeviceRpc(
        String(deviceId),
        { type: MSG.GET_THUMBNAIL, volumeKey: String(volumeKey), path: cleanPath, maxSize: 240 },
        15000
      );
      if (rpcRes.status !== "ok" || !rpcRes.dataBase64) {
        return res.status(404).json({ error: rpcRes.error || "Thumbnail unavailable" });
      }
      const mimeType = rpcRes.mimeType || "image/jpeg";
      const buf = Buffer.from(rpcRes.dataBase64, "base64");
      putThumbCache(legKey, buf);
      await thumbsCol.updateOne(
        { id: legKey },
        { $set: { id: legKey, device_id: String(deviceId), volume_key: String(volumeKey), data_base64: rpcRes.dataBase64, mime_type: mimeType, updated_at: new Date() } },
        { upsert: true }
      );
      res.set("Cache-Control", "private, max-age=86400");
      return res.type(mimeType).send(buf);
    }

    const cacheKey = `${deviceId}:${volumeKey}:${entryId}`;

    // Prefer direct Google Drive thumbnail (0 MB MongoDB + 0 MB Render transfer)
    const cacheCol = await col("file_metadata_cache");
    const entryDoc = await cacheCol.findOne({ id: cacheKey });
    if (!entryDoc) {
      thumbCache.delete(cacheKey);
      const thumbsColCleanup = await col("file_thumbnails");
      await thumbsColCleanup.deleteMany({ id: cacheKey }).catch(() => {});
      return res.status(404).json({ error: "Thumbnail unavailable" });
    }
    const driveAccId = entryDoc?.drive_thumb_account_id || entryDoc?.drive_account_id;
    const driveThumbFileId = entryDoc?.thumb_pack_drive_id || entryDoc?.drive_thumb_id;
    if (driveAccId && driveThumbFileId) {
      try {
        const drivesCol = await col("google_drive_accounts");
        const acc = await drivesCol.findOne({ id: driveAccId, user_id: req.session.userId });
        if (acc && acc.enabled !== false && acc.mode === "lru_cache" && acc.status !== "reauth_required") {
          const ticket = await mintDriveDownloadTicket(acc, driveThumbFileId);
          return res.json({
            provider: "gdrive",
            driveFileId: ticket.driveFileId,
            downloadUrl: ticket.downloadUrl,
            accessToken: ticket.accessToken,
            byteOffset: Number(entryDoc?.thumb_offset || 0),
            byteLength: Number(entryDoc?.thumb_length || 0),
            encryptionVersion: "e2ee-v2",
          });
        }
      } catch {
        // Fall through seamlessly to Mongo thumbnail fallback if Drive token/account fails
      }
    }

    const cached = thumbCache.get(cacheKey);
    if (typeof cached === "string") {
      res.set("Cache-Control", "private, max-age=86400");
      return res.json({ encryptedThumb: cached, encryptionVersion: "e2ee-v1" });
    }

    const thumbsCol = await col("file_thumbnails");
    const dbThumb = await thumbsCol.findOne({ id: cacheKey });
    if (!dbThumb?.encrypted_thumb) {
      return res.status(404).json({ error: "Thumbnail unavailable" });
    }
    putThumbCache(cacheKey, dbThumb.encrypted_thumb);
    res.set("Cache-Control", "private, max-age=86400");
    return res.json({ encryptedThumb: dbThumb.encrypted_thumb, encryptionVersion: "e2ee-v1" });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Thumbnail failed" });
  }
});

async function resolvePackDownloadContext(userId, packIds = []) {
  const cleanIds = Array.from(new Set(packIds.map((id) => String(id || "").trim()).filter(Boolean))).slice(0, 40);
  if (cleanIds.length === 0) return { docsByPack: new Map(), orderedAccountsByPack: new Map() };

  const devsCol = await col("devices");
  const userDevs = await devsCol.find({ user_id: userId }).toArray();
  const userDeviceIds = userDevs.map((d) => String(d.id)).filter(Boolean);
  const ownerFilter =
    userDeviceIds.length > 0
      ? { $or: [{ user_id: userId }, { device_id: { $in: userDeviceIds } }] }
      : { user_id: userId };

  const cacheCol = await col("file_metadata_cache");
  const matched = await cacheCol
    .find({
      ...ownerFilter,
      $or: [
        { thumb_pack_drive_id: { $in: cleanIds } },
        { drive_thumb_id: { $in: cleanIds } },
        { drive_file_id: { $in: cleanIds }, is_thumb_pack: true },
      ],
    })
    .project({
      thumb_pack_drive_id: 1,
      drive_thumb_id: 1,
      drive_file_id: 1,
      drive_thumb_account_id: 1,
      drive_account_id: 1,
    })
    .limit(cleanIds.length * 4)
    .toArray();

  const docsByPack = new Map();
  for (const d of matched) {
    const pId = d.thumb_pack_drive_id || d.drive_thumb_id || d.drive_file_id;
    if (!pId || docsByPack.has(pId)) continue;
    docsByPack.set(pId, d);
  }

  const drivesCol = await col("google_drive_accounts");
  const allAccounts = await drivesCol.find({ user_id: userId }).toArray();
  const orderedAccountsByPack = new Map();
  for (const [pId, d] of docsByPack.entries()) {
    const preferred = [d.drive_thumb_account_id, d.drive_account_id].filter(Boolean);
    const ordered = [
      ...preferred
        .map((aid) => allAccounts.find((a) => a.id === aid))
        .filter((a) => a && a.enabled !== false && a.mode === "lru_cache" && a.status !== "reauth_required"),
      ...allAccounts.filter(
        (a) => a.enabled !== false && a.mode === "lru_cache" && a.status !== "reauth_required" && !preferred.includes(a.id)
      ),
    ];
    orderedAccountsByPack.set(pId, ordered);
  }
  return { docsByPack, orderedAccountsByPack };
}

async function fetchCipherThumbPackBuffer(userId, packId) {
  const cacheKey = `${userId}:${packId}`;
  const { docsByPack, orderedAccountsByPack } = await resolvePackDownloadContext(userId, [packId]);
  if (!docsByPack.has(packId)) {
    throw Object.assign(new Error("Thumbnail pack not found"), { status: 404 });
  }
  const accounts = orderedAccountsByPack.get(packId) || [];
  if (accounts.length === 0) {
    throw Object.assign(new Error("No Google Drive account is assigned the LRU cache role"), { status: 404 });
  }
  const cached = thumbPackCache.get(cacheKey);
  if (Buffer.isBuffer(cached)) {
    // Refresh LRU order
    thumbPackCache.delete(cacheKey);
    thumbPackCache.set(cacheKey, cached);
    return cached;
  }
  if (thumbPackInflight.has(cacheKey)) {
    return thumbPackInflight.get(cacheKey);
  }

  const job = (async () => {
    let lastStatus = 502;
    for (const acc of accounts) {
      const ticket = await mintDriveDownloadTicket(acc, packId).catch(() => null);
      if (!ticket?.downloadUrl || !ticket?.accessToken) continue;
      const upstream = await fetch(ticket.downloadUrl, {
        headers: { Authorization: `Bearer ${ticket.accessToken}` },
      }).catch(() => null);
      if (!upstream) continue;
      if (upstream.ok) {
        const arrBuf = await upstream.arrayBuffer();
        const buf = Buffer.from(arrBuf);
        putThumbPackCache(cacheKey, buf);
        return buf;
      }
      lastStatus = upstream.status;
      if (upstream.status !== 401 && upstream.status !== 403 && upstream.status !== 404) break;
    }
    throw Object.assign(new Error(`Thumbnail pack upstream failed (${lastStatus})`), { status: lastStatus });
  })().finally(() => {
    thumbPackInflight.delete(cacheKey);
  });

  thumbPackInflight.set(cacheKey, job);
  return job;
}

// Fetch an entire E2EE encrypted thumb-pack blob (cached in Render RAM + single-flight)
router.get("/thumb-pack/:packId", requireAuth, async (req, res) => {
  try {
    const packId = String(req.params.packId || "").trim();
    if (!packId) return res.status(400).json({ error: "packId is required" });
    const fullBuf = await fetchCipherThumbPackBuffer(req.session.userId, packId);

    const offsetRaw = req.query.offset;
    const lengthRaw = req.query.length;
    res.set("Cache-Control", "private, max-age=31536000, immutable");
    res.set("X-Thumb-Pack-Size", String(fullBuf.length));

    if (offsetRaw !== undefined && lengthRaw !== undefined) {
      const off = Math.max(0, Number(offsetRaw) || 0);
      const len = Math.max(0, Number(lengthRaw) || 0);
      if (len > 0 && off + len <= fullBuf.length) {
        return res.type("application/octet-stream").send(fullBuf.subarray(off, off + len));
      }
    }
    return res.type("application/octet-stream").send(fullBuf);
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Thumbnail pack fetch failed" });
  }
});

// Mint direct Google Drive tickets for a batch of thumbPackDriveIds (1 RPC for up to 40 packs)
router.post("/thumb-packs/tickets", requireAuth, async (req, res) => {
  try {
    const packIds = Array.isArray(req.body?.packIds) ? req.body.packIds : [];
    const { docsByPack, orderedAccountsByPack } = await resolvePackDownloadContext(req.session.userId, packIds);
    const packs = {};
    for (const pId of docsByPack.keys()) {
      const accs = orderedAccountsByPack.get(pId) || [];
      for (const acc of accs) {
        const ticket = await mintDriveDownloadTicket(acc, pId).catch(() => null);
        if (ticket?.downloadUrl && ticket?.accessToken) {
          packs[pId] = {
            provider: "gdrive",
            driveFileId: ticket.driveFileId,
            downloadUrl: ticket.downloadUrl,
            accessToken: ticket.accessToken,
            accountId: acc.id,
          };
          break;
        }
      }
    }
    return res.json({ packs });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Failed to mint pack tickets" });
  }
});

// Delta-sync feed: only changed/added/deleted entries since a timestamp (epoch ms or ISO)
router.get("/changes", requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const sinceRaw = String(req.query.since || "0").trim();
    const limitNum = Math.min(2000, Math.max(1, Number(req.query.limit || 1000) || 1000));
    const deviceId = String(req.query.deviceId || "").trim();

    let sinceMs = Number(sinceRaw);
    if (!Number.isFinite(sinceMs) || sinceMs < 0) {
      const d = new Date(sinceRaw);
      sinceMs = Number.isFinite(d.getTime()) ? d.getTime() : 0;
    }
    const sinceDate = new Date(sinceMs);

    const devsCol = await col("devices");
    const devs = await devsCol.find({ user_id: userId }).toArray();
    const deviceOnlineMap = new Map(devs.map((d) => [d.id, isDeviceConnected(d.id) || d.status === "online"]));
    const userDeviceIds = Array.from(deviceOnlineMap.keys());
    const catalogVersion = devs.reduce((sum, d) => sum + Number(d.catalog_version || 1), 0);

    const ownerFilter =
      userDeviceIds.length > 0
        ? { $or: [{ user_id: userId }, { device_id: { $in: userDeviceIds } }] }
        : { user_id: userId };

    const cacheCol = await col("file_metadata_cache");
    const filter = {
      ...ownerFilter,
      is_dir: false,
      is_thumb_pack: { $ne: true },
      parent_id: { $ne: "__system" },
      ...(deviceId ? { device_id: deviceId } : {}),
      ...(sinceMs > 0
        ? {
            $or: [
              { updated_at: { $gt: sinceDate } },
              { cached_at: { $gt: sinceDate } },
              { thumb_updated_at: { $gt: sinceDate } },
            ],
          }
        : {}),
    };

    const rows = await cacheCol.find(filter).sort({ updated_at: 1, cached_at: 1 }).limit(limitNum + 1).toArray();
    const hasMore = rows.length > limitNum;
    const slice = hasMore ? rows.slice(0, limitNum) : rows;

    const items = [];
    const removedIds = [];
    let maxTsMs = sinceMs;

    for (const r of slice) {
      const online = Boolean(deviceOnlineMap.get(r.device_id));
      const tsCandidate = r.updated_at || r.thumb_updated_at || r.cached_at || r.modified_at;
      const ms = tsCandidate ? new Date(tsCandidate).getTime() : 0;
      if (Number.isFinite(ms) && ms > maxTsMs) maxTsMs = ms;

      if (r.is_deleted) {
        removedIds.push(r.entry_id || r.id);
      } else {
        items.push(mapCacheRowToDto(r, online));
      }
    }

    return res.json({
      items,
      removedIds,
      serverTimeMs: maxTsMs || Date.now(),
      catalogVersion,
      hasMore,
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Failed to fetch changes" });
  }
});

router.get("/recent", requireAuth, async (req, res) => {
  try {
    const devicesCol = await col("devices");
    const userDevices = await devicesCol.find({ user_id: req.session.userId }).toArray();
    const deviceMap = new Map(userDevices.map((d) => [d.id, d.device_name]));
    if (deviceMap.size === 0) return res.json({ files: [] });

    const cacheCol = await col("file_metadata_cache");
    const allRows = await cacheCol.find({ is_dir: false }).sort({ modified_at: -1 }).limit(30).toArray();
    const files = allRows
      .filter((r) => deviceMap.has(r.device_id))
      .slice(0, 12)
      .map((r) => ({
        deviceId: r.device_id,
        deviceName: deviceMap.get(r.device_id),
        ...mapCacheRowToDto(r, isDeviceConnected(r.device_id)),
      }));

    return res.json({ files });
  } catch {
    return res.status(500).json({ error: "Failed to load recent files" });
  }
});

// Create E2EE encrypted folder metadata (zero plaintext folder names on server)
router.post("/folder", requireAuth, async (req, res) => {
  try {
    const { deviceId, volumeKey = "internal", parentId = "root", entryId, encryptedMeta } = req.body || {};
    if (!deviceId || !entryId || !encryptedMeta) {
      return res.status(400).json({ error: "deviceId, entryId, and encryptedMeta are required" });
    }
    await assertDeviceOwnership(deviceId, req.session.userId);

    const now = new Date();
    const cacheCol = await col("file_metadata_cache");
    const id = `${deviceId}:${volumeKey}:${entryId}`;
    await cacheCol.updateOne(
      { id },
      {
        $set: {
          id,
          device_id: deviceId,
          volume_key: volumeKey,
          entry_id: String(entryId),
          parent_id: String(parentId),
          is_dir: true,
          size: 0,
          modified_at: now,
          encryption_version: "e2ee-v2",
          encrypted_meta: String(encryptedMeta),
          cached_at: now,
        },
      },
      { upsert: true }
    );

    const devicesCol = await col("devices");
    await devicesCol.updateOne({ id: deviceId }, { $inc: { catalog_version: 1 } });

    await logAudit({
      userId: req.session.userId,
      deviceId,
      eventType: "E2EE_FOLDER_CREATED",
      ipAddress: req.ip,
      details: { volumeKey, entryId },
    });

    return res.status(201).json({ ok: true, entryId, parentId, volumeKey });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Failed to create folder" });
  }
});

// Batch-register opaque E2EE folders & files ingested locally on Agent (e.g., via USB)
router.post("/e2ee/batch", requireAuthOrAgentDevice, async (req, res) => {
  try {
    const { deviceId, volumeKey = "internal", items = [], thumbPack = null } = req.body || {};
    if (!deviceId || !["internal", "microsd"].includes(String(volumeKey)) || !Array.isArray(items)) {
      return res.status(400).json({ error: "deviceId, valid volumeKey, and items array are required" });
    }
    if (req.authDeviceId && req.authDeviceId !== String(deviceId)) {
      return res.status(403).json({ error: "Device mismatch" });
    }
    await assertDeviceOwnership(String(deviceId), req.authUserId);

    const now = new Date();
    const cacheCol = await col("file_metadata_cache");
    const referencedDriveIds = Array.from(
      new Set(
        items
          .slice(0, 1000)
          .flatMap((item) => [
            item?.driveAccountId,
            item?.driveThumbAccountId,
            item?.videoCacheAccountId,
          ])
          .filter(Boolean)
          .map(String)
      )
    );
    if (thumbPack?.driveAccountId) referencedDriveIds.push(String(thumbPack.driveAccountId));
    const drivesCol = await col("google_drive_accounts");
    const driveAccounts = referencedDriveIds.length
      ? await drivesCol.find({ user_id: req.authUserId, id: { $in: referencedDriveIds } }).toArray()
      : [];
    const driveAccountsById = new Map(driveAccounts.map((account) => [account.id, account]));
    const ops = [];

    for (const item of items.slice(0, 1000)) {
      const entryId = String(item?.entryId || "").trim();
      const parentId = String(item?.parentId || "root").trim() || "root";
      const encryptedMeta = String(item?.encryptedMeta || "").trim();
      const isDir = Boolean(item?.isDir);
      if (!entryId || !encryptedMeta) continue;

      const driveAccountId = String(item?.driveAccountId || "");
      const requestedCloudRole = String(
        item?.cloudCacheRole || (item?.pinnedImportant ? "important_only" : "")
      );
      if (item?.driveFileId) {
        const account = driveAccountsById.get(driveAccountId);
        const requiredRole = requestedCloudRole || account?.mode;
        const allowedRole = item?.pinnedImportant
          ? requiredRole === "important_only"
          : ["lru_cache", "agent_retrieve"].includes(requiredRole);
        if (
          !account ||
          account.enabled === false ||
          account.status === "reauth_required" ||
          account.mode !== requiredRole ||
          !allowedRole
        ) {
          return res.status(409).json({ error: "Drive file role does not match the assigned provider role" });
        }
      }
      const driveHeadAccountId = String(item?.videoCacheAccountId || driveAccountId);
      if (item?.driveHeadId) {
        const account = driveAccountsById.get(driveHeadAccountId);
        if (
          !account ||
          account.enabled === false ||
          account.status === "reauth_required" ||
          account.mode !== "video_cache"
        ) {
          return res.status(409).json({ error: "Drive video cache role is unavailable" });
        }
      }
      const thumbAccountId = String(item?.driveThumbAccountId || driveAccountId);
      if (item?.thumbPackDriveId) {
        const account = driveAccountsById.get(thumbAccountId);
        if (
          !account ||
          account.enabled === false ||
          account.status === "reauth_required" ||
          account.mode !== "lru_cache"
        ) {
          return res.status(409).json({ error: "Drive thumbnail cache requires an lru_cache account" });
        }
      }

      const id = `${deviceId}:${volumeKey}:${entryId}`;
      const modDate = item?.modifiedAt ? new Date(item.modifiedAt) : now;
      const safeMod = Number.isNaN(modDate.getTime()) ? now : modDate;

      if (isDir) {
        ops.push({
          updateOne: {
            filter: { id },
            update: {
              $set: {
                id,
                user_id: req.authUserId,
                device_id: String(deviceId),
                volume_key: String(volumeKey),
                entry_id: entryId,
                parent_id: parentId,
                is_dir: true,
                size: 0,
                modified_at: safeMod,
                encryption_version: "e2ee-v2",
                encrypted_meta: encryptedMeta,
                cached_at: now,
              },
            },
            upsert: true,
          },
        });
        continue;
      }

      const encVer = String(item?.encryptionVersion || "e2ee-v3");
      const wrappedFek = String(item?.wrappedFek || "").trim();
      const relPath = String(item?.relativePath || `.cloudora-vault/${entryId}.clde3`).trim();
      if (!["e2ee-v1", "e2ee-v2", "e2ee-v3"].includes(encVer) || !wrappedFek) continue;
      if (!relPath.startsWith(".cloudora-vault/") || relPath.includes("..")) {
        return res.status(400).json({ error: "All Agent E2EE file paths must reside inside .cloudora-vault/" });
      }

      ops.push({
        updateOne: {
          filter: { id },
          update: {
            $set: {
              id,
              user_id: req.authUserId,
              device_id: String(deviceId),
              volume_key: String(volumeKey),
              entry_id: entryId,
              parent_id: parentId,
              relative_path: relPath,
              storage_backend: item?.driveFileId ? "hybrid" : "agent",
              on_agent: item?.onAgent !== undefined ? Boolean(item.onAgent) : true,
              is_dir: false,
              size: Number(item?.size || 0),
              plain_size: Number(item?.plainSize || item?.size || 0),
              chunk_size: Number(item?.chunkSize || 4 * 1024 * 1024),
              modified_at: safeMod,
              encryption_version: encVer,
              key_version: Number(item?.keyVersion || 1),
              vault_key_version: Number(item?.vaultKeyVersion || item?.keyVersion || 1),
              wrapped_fek: wrappedFek,
              ...(item?.keyWrapNonce ? { key_wrap_nonce: String(item.keyWrapNonce) } : {}),
              ...(item?.vaultId ? { vault_id: String(item.vaultId) } : {}),
              ...(item?.frameSize ? { frame_size: Number(item.frameSize) } : {}),
              ...(item?.integrityHash ? { integrity_hash: String(item.integrityHash) } : {}),
              ...(item?.pinnedImportant ? { pinned_important: true } : {}),
              ...(item?.driveAccountId ? { drive_account_id: driveAccountId } : {}),
              ...(item?.driveFileId
                ? { cloud_cache_role: requestedCloudRole || driveAccountsById.get(driveAccountId)?.mode }
                : {}),
              ...(item?.driveFileId
                ? {
                    drive_file_id: String(item.driveFileId),
                    drive_size: Number(item?.size || 0),
                    drive_last_accessed_at: now,
                  }
                : {}),
              ...(item?.driveHeadId
                ? {
                    drive_head_id: String(item.driveHeadId),
                    video_cache_provider: "gdrive",
                    video_cache_account_id: driveHeadAccountId,
                    video_cache_file_id: String(item.driveHeadId),
                  }
                : {}),
              ...(item?.thumbPackDriveId
                ? {
                    drive_thumb_account_id: String(item?.driveThumbAccountId || item?.driveAccountId || ""),
                    thumb_pack_drive_id: String(item.thumbPackDriveId),
                    thumb_offset: Number(item?.thumbOffset || 0),
                    thumb_length: Number(item?.thumbLength || 0),
                    thumb_updated_at: now,
                  }
                : {}),
              ...(item?.packId ? { pack_id: String(item.packId) } : {}),
              stream_header: String(item?.streamHeader || ""),
              encrypted_meta: encryptedMeta,
              cached_at: now,
              updated_at: now,
              uploaded_at: item?.uploadedAt ? sanitizeCaptureDate(item.uploadedAt, now) : now,
              ...(() => {
                const taken = sanitizeCaptureDate(item?.takenAt || safeMod, safeMod);
                const buckets = extractDateBuckets(taken, item?.tzOffsetMinutes);
                return {
                  taken_at: taken,
                  capture_year: buckets.year,
                  capture_month: buckets.month,
                  capture_day: buckets.day,
                  media_kind: inferMediaKind({
                    media_kind: item?.mediaKind,
                    vault_id: item?.vaultId,
                    mime_category: item?.mimeCategory,
                    relative_path: relPath,
                  }),
                  ...(item?.width ? { width: Number(item.width) } : {}),
                  ...(item?.height ? { height: Number(item.height) } : {}),
                  ...(item?.durationMs !== undefined ? { duration_ms: Number(item.durationMs) } : {}),
                  ...(item?.isScreenshot !== undefined ? { is_screenshot: Boolean(item.isScreenshot) } : {}),
                  ...(item?.isFavorite !== undefined ? { is_favorite: Boolean(item.isFavorite) } : {}),
                  ...(item?.isArchived !== undefined ? { is_archived: Boolean(item.isArchived) } : {}),
                };
              })(),
            },
            $unset: { name: "", parent_path: "", mime_category: "" },
          },
          upsert: true,
        },
      });
    }

    if (thumbPack?.driveAccountId && thumbPack?.thumbPackDriveId && Number(thumbPack?.packSize || 0) > 0) {
      const account = driveAccountsById.get(String(thumbPack.driveAccountId));
      if (
        !account ||
        account.enabled === false ||
        account.status === "reauth_required" ||
        account.mode !== "lru_cache"
      ) {
        return res.status(409).json({ error: "Drive thumbnail packs require an lru_cache account" });
      }
      ops.push({
        updateOne: {
          filter: { id: `${deviceId}:${volumeKey}:__thumbpack:${thumbPack.thumbPackDriveId}` },
          update: {
            $set: {
              id: `${deviceId}:${volumeKey}:__thumbpack:${thumbPack.thumbPackDriveId}`,
              user_id: req.authUserId,
              device_id: String(deviceId),
              volume_key: String(volumeKey),
              entry_id: `__thumbpack:${thumbPack.thumbPackDriveId}`,
              parent_id: "__system",
              is_dir: false,
              is_thumb_pack: true,
              drive_account_id: String(thumbPack.driveAccountId),
              drive_file_id: String(thumbPack.thumbPackDriveId),
              drive_size: Number(thumbPack.packSize),
              pinned_important: true,
              cached_at: now,
            },
          },
          upsert: true,
        },
      });
    }

    const registered = ops.length;
    if (registered > 0) {
      await cacheCol.bulkWrite(ops, { ordered: false });
      await invalidateUserPhotoCaches(req.authUserId);
      const devicesCol = await col("devices");
      await devicesCol.updateOne({ id: String(deviceId) }, { $inc: { catalog_version: 1 } });
      broadcastToUser(req.authUserId, {
        type: "CATALOG_UPDATED",
        deviceId: String(deviceId),
        volumeKey: String(volumeKey),
      });
      recordActivityEvent({
        userId: req.authUserId,
        category: "upload",
        action: "batch_registered",
        deviceId: String(deviceId),
        itemCount: items.length,
        status: "ok",
        backupStatus: "backed_up",
      }).catch(() => {});
    }

    return res.status(201).json({ ok: true, registered });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Failed to register E2EE batch" });
  }
});

async function pushDocToPermittedCloud({ userId, deviceId, volumeKey, doc, purpose, origin = "" }) {
  const docSize = Number(doc.size || 0);
  const target = await selectCloudTargetForPurpose({ userId, encryptedSize: docSize, purpose });
  if (!target.ok) {
    return { ok: false, reason: target.reason };
  }

  const cacheCol = await col("file_metadata_cache");
  const entryId = String(doc.entry_id || doc.id);
  const vol = String(doc.volume_key || volumeKey || "internal");
  const flowStage = purpose === "important" ? "pin_important" : "save_to_cloud";

  if (!isDeviceConnected(String(deviceId))) {
    await cacheCol.updateOne(
      { id: doc.id },
      { $set: purpose === "important" ? { pin_pending_stage: true } : { fetch_when_online: true } }
    );
    return { ok: true, status: "queued_for_agent", provider: target.providerName };
  }

  const reqId = crypto.randomUUID();
  const encHints = {
    encryptionVersion: doc.encryption_version || "",
    wrappedFek: doc.wrapped_fek || "",
    keyVersion: doc.key_version || 1,
    vaultId: doc.vault_id || "",
    vaultKeyVersion: doc.vault_key_version || doc.key_version || 1,
    keyWrapNonce: doc.key_wrap_nonce || "",
    userId: String(userId),
  };

  const flightKey = buildStageFlightKey({
    deviceId: String(deviceId),
    volumeKey: vol,
    fileId: entryId,
    offset: 0,
    length: 0,
    purpose: purpose === "important" ? "important" : "retrieve",
  });

  try {
    const flightRes = await runSingleFlightStage(flightKey, async ({ registerRequestId, release }) => {
      try {
        if (target.providerName === "gdrive" && target.driveAccount) {
          const accLabel = target.driveAccount.email || target.driveAccount.label || target.driveAccount.id;
          const roleMode = target.driveAccount.mode || (purpose === "important" ? "important_only" : "lru_cache");
          const session = await initiateDriveResumableUpload({
            accountDoc: target.driveAccount._doc,
            fileName: `${entryId}.clde3`,
            sizeBytes: docSize,
            origin,
          });
          registerRequestId(reqId, String(deviceId), String(userId));
          setOnDemandStageOutcome(reqId, {
            status: "pending",
            stage: flowStage,
            provider: "gdrive",
            accountLabel: accLabel,
            role: roleMode,
            fileId: entryId,
            fileName: entryId,
          });
          const rpcRes = await sendDeviceRpc(
            String(deviceId),
            {
              type: MSG.STAGE_TO_DRIVE_ON_DEMAND,
              requestId: reqId,
              uploadKind: "gdrive",
              provider: "gdrive",
              volumeKey: vol,
              fileId: entryId,
              relativePath: doc.relative_path || `.cloudora-vault/${entryId}.clde3`,
              driveAccountId: session.accountId,
              sessionUri: session.sessionUri,
              accessToken: session.accessToken,
              offset: 0,
              length: 0,
              isSegmentedWindow: false,
              ...encHints,
            },
            120000
          );
          if (rpcRes?.status === "error") {
            throw Object.assign(new Error(rpcRes.error || "Google Drive upload failed on Agent"), { status: 502 });
          }
          return {
            ok: true,
            status: "stored_in_cloud",
            provider: "gdrive",
            driveStageSession: {
              accountId: session.accountId,
              sessionUri: session.sessionUri,
              accessToken: session.accessToken,
              driveFileId: session.driveFileId,
            },
          };
        }

        // S3 provider permitted by user (Tigris / DBByte / Filebase / B2)
        const provName = target.providerName;
        const inst = target.provider;
        const roleMode = purpose === "important" ? "important_only" : "lru_cache";
        await evictOldestS3CacheObjects(userId, provName, docSize);
        const keyPrefix = purpose === "important" ? "important" : "cache";
        const objectKey = `${keyPrefix}/${userId}/${deviceId}/${entryId.replace(/[^A-Za-z0-9_-]/g, "")}.clde`;
        const uploadUrl = await inst.presignUpload({ objectKey, expiresSec: 900, contentLength: docSize });

        registerRequestId(reqId, String(deviceId), String(userId));
        setOnDemandStageOutcome(reqId, {
          status: "pending",
          stage: flowStage,
          provider: provName,
          accountLabel: provName,
          role: roleMode,
          fileId: entryId,
          fileName: entryId,
        });

        const rpcRes = await sendDeviceRpc(
          String(deviceId),
          {
            type: MSG.STAGE_TO_DRIVE_ON_DEMAND,
            requestId: reqId,
            uploadKind: "s3",
            provider: provName,
            objectKey,
            uploadUrl,
            volumeKey: vol,
            fileId: entryId,
            relativePath: doc.relative_path || `.cloudora-vault/${entryId}.clde3`,
            offset: 0,
            length: 0,
            isSegmentedWindow: false,
            ...encHints,
          },
          120000
        );
        if (rpcRes?.status === "error") {
          throw Object.assign(new Error(rpcRes.error || `${provName} upload failed on Agent`), { status: 502 });
        }
        return { ok: true, status: "stored_in_cloud", provider: provName };
      } finally {
        release();
      }
    });

    if (flightRes?.deduplicated) {
      return {
        ok: true,
        status: flightRes.status || "syncing_to_cloud",
        provider: flightRes.provider || target.providerName,
      };
    }
    return flightRes;
  } catch (err) {
    if (err?.code === "RPC_TIMEOUT") {
      await cacheCol.updateOne(
        { id: doc.id },
        { $set: purpose === "important" ? { pin_pending_stage: true } : { fetch_when_online: true } }
      );
      return { ok: true, status: "syncing_to_cloud", provider: target.providerName };
    }
    throw err;
  }
}

// Explicit Operation 1: Save selected file(s) to Cloud LRU (STRICTLY uses providers with 'lru_cache' role)
router.post("/save-cloud-lru", requireAuth, async (req, res) => {
  try {
    const { deviceId, volumeKey = "internal", entryId = "", items = null } = req.body || {};
    if (!deviceId) {
      return res.status(400).json({ error: "deviceId is required" });
    }
    await assertDeviceOwnership(String(deviceId), req.session.userId);

    const targets = Array.isArray(items) && items.length > 0
      ? items
      : entryId
      ? [{ entryId, volumeKey }]
      : [];
    if (targets.length === 0) {
      return res.status(400).json({ error: "entryId or items is required" });
    }

    const cacheCol = await col("file_metadata_cache");
    const results = [];
    for (const item of targets.slice(0, 50)) {
      const eid = String(item?.entryId || "").trim();
      const vol = String(item?.volumeKey || volumeKey || "internal");
      if (!eid) continue;
      const doc =
        (await cacheCol.findOne({ id: `${deviceId}:${vol}:${eid}` })) ||
        (await cacheCol.findOne({ user_id: req.session.userId, device_id: String(deviceId), entry_id: eid }));
      if (!doc || doc.is_dir) continue;

      const inCloudLru = await isDocInCloudLruStorage(req.session.userId, doc);
      const { inDedicatedImportant } = await isDocInDedicatedImportantStorage(req.session.userId, doc);
      if (inCloudLru || inDedicatedImportant) {
        await cacheCol.updateOne(
          { id: doc.id },
          {
            $set: {
              ...(doc.drive_file_id ? { drive_last_accessed_at: new Date() } : {}),
              ...(doc.cloud_cache_key || doc.filebase_object_key ? { cloud_cache_last_accessed_at: new Date() } : {}),
            },
          }
        );
        results.push({ entryId: eid, status: "already_in_cloud", provider: doc.cloud_cache_provider || (doc.drive_file_id ? "gdrive" : "filebase") });
        continue;
      }

      const pushRes = await pushDocToPermittedCloud({
        userId: req.session.userId,
        deviceId: String(deviceId),
        volumeKey: vol,
        doc,
        purpose: "cache",
        origin: String(req.headers.origin || ""),
      });
      if (!pushRes.ok) {
        return res.status(400).json({ error: pushRes.reason });
      }
      results.push({ entryId: eid, status: pushRes.status, provider: pushRes.provider });
    }

    const devicesCol = await col("devices");
    await devicesCol.updateOne({ id: String(deviceId) }, { $inc: { catalog_version: 1 } });
    return res.json({ ok: true, results });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Failed to save to Cloud LRU" });
  }
});

// Explicit Operation 2: Mark/unmark a file as Important (protected from Cloud LRU eviction; obeys 'important_only' & 'lru_cache')
router.patch("/:entryId/pin", requireAuth, async (req, res) => {
  try {
    const entryId = String(req.params.entryId || "").trim();
    const { deviceId, volumeKey = "internal", pinnedImportant = true } = req.body || {};
    if (!deviceId || !entryId) {
      return res.status(400).json({ error: "deviceId and entryId are required" });
    }
    await assertDeviceOwnership(String(deviceId), req.session.userId);
    const cacheCol = await col("file_metadata_cache");
    const id = `${deviceId}:${volumeKey}:${entryId}`;
    const doc = await cacheCol.findOne({ id });
    if (!doc) {
      return res.status(404).json({ error: "File not found" });
    }

    const wantPinned = Boolean(pinnedImportant);
    const inCloudLru = await isDocInCloudLruStorage(req.session.userId, doc);
    const { hasDedicatedImportant, inDedicatedImportant } = await isDocInDedicatedImportantStorage(
      req.session.userId,
      doc
    );
    const alreadyStoredForPin = hasDedicatedImportant ? inDedicatedImportant : inCloudLru;
    let driveStageSession = null;
    let pushedProvider = doc.cloud_cache_provider || (doc.drive_file_id ? "gdrive" : null);
    let pushStatus = alreadyStoredForPin ? "already_in_cloud" : "unpinned";

    if (wantPinned && !alreadyStoredForPin) {
      const pushRes = await pushDocToPermittedCloud({
        userId: req.session.userId,
        deviceId: String(deviceId),
        volumeKey: String(volumeKey),
        doc,
        purpose: "important",
        origin: String(req.headers.origin || ""),
      });
      if (!pushRes.ok) {
        return res.status(400).json({ error: pushRes.reason });
      }
      driveStageSession = pushRes.driveStageSession || null;
      pushedProvider = pushRes.provider || null;
      pushStatus = pushRes.status || "syncing_to_cloud";
    }

    await cacheCol.updateOne(
      { id },
      {
        $set: {
          pinned_important: wantPinned,
          pin_pending_stage:
            wantPinned && !alreadyStoredForPin && (pushStatus === "queued_for_agent" || pushStatus === "syncing_to_cloud"),
          ...(doc.drive_file_id ? { drive_last_accessed_at: new Date() } : {}),
          ...(doc.cloud_cache_key || doc.filebase_object_key ? { cloud_cache_last_accessed_at: new Date() } : {}),
        },
      }
    );

    const freshDoc = pushStatus === "stored_in_cloud" ? (await cacheCol.findOne({ id })) || doc : doc;
    const devicesCol = await col("devices");
    await devicesCol.updateOne({ id: String(deviceId) }, { $inc: { catalog_version: 1 } });

    return res.json({
      ok: true,
      entryId,
      pinnedImportant: wantPinned,
      inDrive: Boolean(freshDoc.drive_file_id),
      inCloudCache:
        Boolean(freshDoc.cloud_cache_key || freshDoc.filebase_object_key || freshDoc.drive_file_id) ||
        pushStatus === "stored_in_cloud",
      provider: pushedProvider,
      status: pushStatus,
      needsAgentSync: wantPinned && !alreadyStoredForPin && pushStatus === "queued_for_agent",
      driveStageSession,
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Failed to update Important pin status" });
  }
});

// Update encrypted metadata on rename (zero plaintext names on server)
router.post("/rename", requireAuth, async (req, res) => {
  try {
    const { deviceId, volumeKey = "internal", entryId, encryptedMeta } = req.body || {};
    if (!deviceId || !entryId || !encryptedMeta) {
      return res.status(400).json({ error: "deviceId, entryId, and encryptedMeta are required" });
    }
    await assertDeviceOwnership(deviceId, req.session.userId);

    const cacheCol = await col("file_metadata_cache");
    const id = `${deviceId}:${volumeKey}:${entryId}`;
    const result = await cacheCol.updateOne(
      { id },
      { $set: { encrypted_meta: String(encryptedMeta), modified_at: new Date() } }
    );
    if (result.matchedCount === 0) {
      return res.status(404).json({ error: "Entry not found" });
    }

    const devicesCol = await col("devices");
    await devicesCol.updateOne({ id: deviceId }, { $inc: { catalog_version: 1 } });

    await logAudit({
      userId: req.session.userId,
      deviceId,
      eventType: "E2EE_ENTRY_RENAMED",
      ipAddress: req.ip,
      details: { volumeKey, entryId },
    });

    return res.json({ ok: true, entryId });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Failed to rename" });
  }
});

// Move E2EE entry by updating opaque parent_id and encrypted_meta
router.post("/move", requireAuth, async (req, res) => {
  try {
    const { deviceId, volumeKey = "internal", entryId, targetParentId = "root", encryptedMeta } = req.body || {};
    if (!deviceId || !entryId || !encryptedMeta) {
      return res.status(400).json({ error: "deviceId, entryId, and encryptedMeta are required" });
    }
    await assertDeviceOwnership(deviceId, req.session.userId);

    const cacheCol = await col("file_metadata_cache");
    const id = `${deviceId}:${volumeKey}:${entryId}`;
    const result = await cacheCol.updateOne(
      { id },
      {
        $set: {
          parent_id: String(targetParentId),
          encrypted_meta: String(encryptedMeta),
          modified_at: new Date(),
        },
      }
    );
    if (result.matchedCount === 0) {
      return res.status(404).json({ error: "Entry not found" });
    }

    const devicesCol = await col("devices");
    await devicesCol.updateOne({ id: deviceId }, { $inc: { catalog_version: 1 } });

    await logAudit({
      userId: req.session.userId,
      deviceId,
      eventType: "E2EE_ENTRY_MOVED",
      ipAddress: req.ip,
      details: { volumeKey, entryId },
    });

    return res.json({ ok: true, entryId });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Failed to move" });
  }
});

const activeDeletePurges = new Set();

export async function waitForPendingDeletePurges() {
  while (activeDeletePurges.size > 0) {
    await Promise.allSettled(Array.from(activeDeletePurges));
  }
}

async function runWithConcurrency(items, concurrency, fn) {
  if (!Array.isArray(items) || items.length === 0) return;
  const workers = Math.min(Math.max(1, concurrency), items.length);
  let idx = 0;
  await Promise.all(
    Array.from({ length: workers }, async () => {
      while (idx < items.length) {
        const cur = items[idx++];
        await fn(cur).catch(() => {});
      }
    })
  );
}

export async function permanentlyDeleteCacheDocs({
  userId,
  docsToDelete = [],
  defaultDeviceId = "",
  defaultVolumeKey = "internal",
  ipAddress = "",
  auditEventType = "E2EE_ENTRY_DELETED",
  auditDetails = {},
  waitForPurge = null,
}) {
  if (!Array.isArray(docsToDelete) || docsToDelete.length === 0) return { deletedCount: 0 };

  const cacheCol = await col("file_metadata_cache");
  const pendingDeletesCol = await col("pending_agent_deletes");
  const drivesCol = await col("google_drive_accounts");
  const userDriveAccs = await drivesCol.find({ user_id: userId }).toArray();
  const driveMap = new Map(userDriveAccs.map((a) => [a.id, a]));
  const providerCache = new Map();
  const getCachedProvider = async (provKey) => {
    if (!provKey) return null;
    if (providerCache.has(provKey)) return providerCache.get(provKey);
    const inst = await getProviderInstanceForUser(userId, provKey).catch(() => null);
    providerCache.set(provKey, inst);
    return inst;
  };

  const deleteIds = [];
  const allEntryIds = [];
  const entriesByDevice = new Map();
  const thumbKeys = new Set();
  const thumbPackRefs = new Map();
  const touchedDeviceIds = new Set();

  // Deduplicated purge task lists (never run sequentially inside doc collection!)
  const driveDeletesMap = new Map(); // `${accId}:${fileId}` -> { acc, fileId }
  const cloudDeletesMap = new Map(); // `${provKey}:${objectKey}` -> { provKey, objectKey }
  const agentTasksByDevice = new Map(); // devId -> [{ pendingId, vol, path, fileId }]
  const seenPendingIds = new Set();

  const queueDriveDelete = (accId, fileId) => {
    if (!accId || !fileId) return;
    const acc = driveMap.get(accId);
    if (!acc) return;
    const k = `${accId}:${fileId}`;
    if (!driveDeletesMap.has(k)) driveDeletesMap.set(k, { acc, fileId: String(fileId) });
  };

  const queueCloudDelete = (provKey, objectKey) => {
    if (!provKey || !objectKey) return;
    const k = `${provKey}:${objectKey}`;
    if (!cloudDeletesMap.has(k)) cloudDeletesMap.set(k, { provKey: String(provKey), objectKey: String(objectKey) });
  };

  for (const doc of docsToDelete) {
    const devId = String(doc.device_id || defaultDeviceId || "");
    const vol = String(doc.volume_key || defaultVolumeKey || "internal");
    if (devId) touchedDeviceIds.add(devId);
    deleteIds.push(doc.id);
    thumbKeys.add(doc.id);
    if (doc.entry_id) {
      allEntryIds.push(doc.entry_id);
      if (devId) {
        if (!entriesByDevice.has(devId)) entriesByDevice.set(devId, []);
        entriesByDevice.get(devId).push(doc.entry_id);
        thumbKeys.add(`${devId}:${vol}:${doc.entry_id}`);
      }
    }
    if (doc.relative_path) {
      const cleanRel = String(doc.relative_path).replace(/^\/+/, "");
      if (devId) thumbKeys.add(`${devId}:${vol}:${cleanRel}`);
    }
    if (doc.thumb_pack_drive_id) {
      thumbPackRefs.set(doc.thumb_pack_drive_id, doc.drive_thumb_account_id || doc.drive_account_id || "");
    }

    queueDriveDelete(doc.drive_account_id, doc.drive_file_id);
    queueDriveDelete(doc.drive_thumb_account_id, doc.drive_thumb_id);
    queueDriveDelete(doc.video_cache_account_id || doc.drive_account_id, doc.video_cache_file_id || doc.drive_head_id);

    queueCloudDelete(doc.cloud_cache_provider, doc.cloud_cache_key);
    if (doc.video_cache_provider && doc.video_cache_provider !== "gdrive") {
      queueCloudDelete(doc.video_cache_provider, doc.video_cache_key);
    }
    queueCloudDelete(doc.video_cache_stage_provider, doc.video_cache_stage_key);
    queueCloudDelete("b2_emergency", doc.b2_object_key);
    if (doc.b2_head_key !== doc.video_cache_key) queueCloudDelete("b2_emergency", doc.b2_head_key);
    if (doc.b2_stage_key !== doc.video_cache_stage_key) queueCloudDelete("b2_emergency", doc.b2_stage_key);
    if (doc.filebase_object_key !== doc.cloud_cache_key) queueCloudDelete("filebase", doc.filebase_object_key);

    if (devId) {
      const hasVaultRel = Boolean(doc.relative_path && String(doc.relative_path).startsWith(".cloudora-vault/"));
      const fallbackVaultPath =
        doc.entry_id && !doc.is_dir && !hasVaultRel
          ? `.cloudora-vault/${doc.entry_id}.${doc.encryption_version === "e2ee-v2" ? "clde2" : "clde"}`
          : "";
      const agentPaths = Array.from(new Set([doc.relative_path, fallbackVaultPath].filter(Boolean)));
      for (const agentPath of agentPaths) {
        const pendingId = `${devId}:${vol}:${agentPath}`;
        if (seenPendingIds.has(pendingId)) continue;
        seenPendingIds.add(pendingId);
        if (!agentTasksByDevice.has(devId)) agentTasksByDevice.set(devId, []);
        agentTasksByDevice.get(devId).push({
          pendingId,
          devId,
          vol,
          path: agentPath,
          fileId: doc.entry_id || "",
        });
      }
    }
  }

  // PHASE A (Fast synchronous MongoDB + pending durability pass):
  // Delete metadata, thumbnails, shares, transfers, delivery jobs in bulk (<50ms for 1,000+ docs)
  await cacheCol.deleteMany({ id: { $in: deleteIds } });

  const thumbsCol = await col("file_thumbnails");
  const thumbOrFilters = [{ id: { $in: Array.from(thumbKeys) } }];
  for (const [devId, entryIds] of entriesByDevice.entries()) {
    if (entryIds.length > 0) {
      thumbOrFilters.push({ device_id: devId, entry_id: { $in: entryIds } });
    }
  }
  await thumbsCol.deleteMany({ $or: thumbOrFilters });
  for (const delKey of thumbKeys) {
    thumbCache.delete(delKey);
  }

  // Single query to find which shared thumb packs now have zero remaining references
  if (thumbPackRefs.size > 0) {
    const packIds = Array.from(thumbPackRefs.keys());
    const remainingPackDocs = await cacheCol
      .find({ thumb_pack_drive_id: { $in: packIds }, is_thumb_pack: { $ne: true } })
      .project({ thumb_pack_drive_id: 1 })
      .toArray();
    const stillReferenced = new Set(remainingPackDocs.map((r) => r.thumb_pack_drive_id).filter(Boolean));
    const orphanPackIds = [];
    for (const [packDriveId, packAccId] of thumbPackRefs.entries()) {
      if (!stillReferenced.has(packDriveId)) {
        orphanPackIds.push(packDriveId);
        thumbPackCache.delete(`${userId}:${packDriveId}`);
        queueDriveDelete(packAccId, packDriveId);
      }
    }
    if (orphanPackIds.length > 0) {
      await cacheCol.deleteMany({ is_thumb_pack: true, drive_file_id: { $in: orphanPackIds } }).catch(() => {});
    }
  }

  if (allEntryIds.length > 0) {
    const colItemsCol = await col("collection_items");
    const sharesCol = await col("shared_links");
    const transfersCol = await col("transfers");
    const jobsCol = await col("delivery_jobs");
    const secondaryOps = [colItemsCol.deleteMany({ user_id: userId, entry_id: { $in: allEntryIds } })];
    for (const [devId, entryIds] of entriesByDevice.entries()) {
      if (entryIds.length === 0) continue;
      secondaryOps.push(sharesCol.deleteMany({ device_id: devId, file_id: { $in: entryIds } }));
      secondaryOps.push(transfersCol.deleteMany({ device_id: devId, file_id: { $in: entryIds } }));
      secondaryOps.push(jobsCol.deleteMany({ dest_device_id: devId, file_id: { $in: entryIds } }));
    }
    await Promise.all(secondaryOps);
  }

  // Durably upsert all pending Agent deletes in ONE bulkWrite before returning
  const pendingBulkOps = [];
  const now = new Date();
  for (const tasks of agentTasksByDevice.values()) {
    for (const t of tasks) {
      pendingBulkOps.push({
        updateOne: {
          filter: { id: t.pendingId },
          update: {
            $set: {
              id: t.pendingId,
              device_id: t.devId,
              volume_key: t.vol,
              path: t.path,
              file_id: t.fileId,
              created_at: now,
            },
          },
          upsert: true,
        },
      });
    }
  }
  if (pendingBulkOps.length > 0) {
    await pendingDeletesCol.bulkWrite(pendingBulkOps, { ordered: false }).catch(() => {});
  }

  await invalidateUserPhotoCaches(userId);
  if (touchedDeviceIds.size > 0) {
    const devicesCol = await col("devices");
    await devicesCol.updateMany(
      { id: { $in: Array.from(touchedDeviceIds) } },
      { $inc: { catalog_version: 1 } }
    );
  }
  broadcastToUser(userId, { type: "CATALOG_UPDATED", deletedCount: docsToDelete.length });

  await logAudit({
    userId,
    deviceId: defaultDeviceId || Array.from(touchedDeviceIds)[0] || "",
    eventType: auditEventType,
    ipAddress,
    details: { deletedCount: docsToDelete.length, ...auditDetails },
  });

  recordActivityEvent({
    userId,
    category: "deletion",
    action: "permanent_delete",
    deviceId: defaultDeviceId || Array.from(touchedDeviceIds)[0] || "",
    itemCount: docsToDelete.length,
    status: "ok",
  }).catch(() => {});

  // PHASE B (Fast Parallel Cloud & Batched Agent Purge):
  const executePurge = async () => {
    const driveTasks = Array.from(driveDeletesMap.values());
    const cloudTasks = Array.from(cloudDeletesMap.values());

    // Pre-warm unique storage providers cleanly
    const provKeys = Array.from(new Set(cloudTasks.map((t) => t.provKey)));
    await Promise.all(provKeys.map((k) => getCachedProvider(k)));

    const drivePromise = runWithConcurrency(driveTasks, 16, async ({ acc, fileId }) => {
      await deleteDriveFile(acc, fileId).catch(() => false);
    });

    const cloudPromise = runWithConcurrency(cloudTasks, 20, async ({ provKey, objectKey }) => {
      const prov = await getCachedProvider(provKey);
      if (prov?.isConfigured()) {
        await prov.deleteObject(objectKey).catch(() => false);
      } else if (provKey === "b2_emergency") {
        await deleteB2Object(objectKey).catch(() => false);
      } else if (provKey === "filebase") {
        await new FilebaseStorageProvider().deleteObject(objectKey).catch(() => false);
      }
    });

    const agentPromise = Promise.all(
      Array.from(agentTasksByDevice.entries()).map(async ([devId, tasks]) => {
        if (!isDeviceConnected(devId) || tasks.length === 0) return;
        const BATCH_SZ = 200;
        for (let i = 0; i < tasks.length; i += BATCH_SZ) {
          if (!isDeviceConnected(devId)) break;
          const chunk = tasks.slice(i, i + BATCH_SZ);
          try {
            await sendDeviceRpc(
              devId,
              {
                type: MSG.DELETE_FILES_BATCH,
                items: chunk.map((t) => ({
                  volumeKey: t.vol,
                  path: t.path,
                  fileId: t.fileId,
                })),
              },
              60000
            );
            await pendingDeletesCol.deleteMany({ id: { $in: chunk.map((t) => t.pendingId) } }).catch(() => {});
          } catch {
            // Fallback to bounded parallel single DELETE_FILE RPCs for legacy APK versions
            await runWithConcurrency(chunk, 10, async (t) => {
              if (!isDeviceConnected(devId)) return;
              await sendDeviceRpc(devId, {
                type: MSG.DELETE_FILE,
                volumeKey: t.vol,
                path: t.path,
                fileId: t.fileId,
              });
              await pendingDeletesCol.deleteOne({ id: t.pendingId }).catch(() => {});
            });
          }
        }
      })
    );

    await Promise.all([drivePromise, cloudPromise, agentPromise]);
  };

  const shouldWaitInline = waitForPurge !== null ? Boolean(waitForPurge) : docsToDelete.length <= 20;
  if (shouldWaitInline) {
    await executePurge();
    return { deletedCount: docsToDelete.length, purgeQueued: false };
  }

  const bgTask = Promise.resolve()
    .then(() => executePurge())
    .catch((err) => {
      console.error("[DeletePurge] Background purge warning:", err?.message || err);
    })
    .finally(() => {
      activeDeletePurges.delete(bgTask);
    });
  activeDeletePurges.add(bgTask);

  return { deletedCount: docsToDelete.length, purgeQueued: true };
}

async function expandFolderDescendants(cacheCol, deviceId, volumeKey, seedDocs = []) {
  const seenIds = new Set();
  const docsToDelete = [];
  const folderQueue = [];
  const folderPaths = [];

  for (const doc of seedDocs) {
    if (!doc || seenIds.has(doc.id)) continue;
    seenIds.add(doc.id);
    docsToDelete.push(doc);
    if (doc.is_dir) {
      if (doc.entry_id) folderQueue.push(doc.entry_id);
      if (doc.relative_path) folderPaths.push(String(doc.relative_path));
    }
  }

  // BFS in batches of parent_id values instead of 1 query per folder
  while (folderQueue.length > 0) {
    const parentBatch = folderQueue.splice(0, 200);
    const children = await cacheCol
      .find({ device_id: deviceId, volume_key: volumeKey, parent_id: { $in: parentBatch } })
      .toArray();
    for (const child of children) {
      if (!seenIds.has(child.id)) {
        seenIds.add(child.id);
        docsToDelete.push(child);
        if (child.is_dir && child.entry_id) folderQueue.push(child.entry_id);
      }
    }
  }

  if (folderPaths.length > 0) {
    const pathChildren = await cacheCol
      .find({
        device_id: deviceId,
        volume_key: volumeKey,
        $or: folderPaths.slice(0, 100).map((rp) => {
          const escaped = rp.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
          return { relative_path: { $regex: `^${escaped}/` } };
        }),
      })
      .toArray();
    for (const child of pathChildren) {
      if (!seenIds.has(child.id)) {
        seenIds.add(child.id);
        docsToDelete.push(child);
      }
    }
  }
  return docsToDelete;
}

// High-speed bulk delete endpoint for Web & Android multi-selection (up to 2,500 items per request)
router.post("/delete-batch", requireAuth, async (req, res) => {
  try {
    const {
      deviceId,
      volumeKey = "internal",
      items = [],
      entryIds = [],
      paths = [],
    } = req.body || {};
    if (!deviceId) {
      return res.status(400).json({ error: "deviceId is required" });
    }
    await assertDeviceOwnership(String(deviceId), req.session.userId);

    const cleanEntryIds = [];
    const cleanPaths = [];
    const directIds = [];

    if (Array.isArray(items)) {
      for (const it of items.slice(0, 2500)) {
        const eid = String(it?.entryId || "").trim();
        const p = String(it?.path || it?.relativePath || "").trim();
        if (eid) {
          cleanEntryIds.push(eid);
          directIds.push(`${deviceId}:${volumeKey}:${eid}`);
        } else if (p) {
          cleanPaths.push(p);
          directIds.push(`${deviceId}:${volumeKey}:${p}`);
          directIds.push(p);
        }
      }
    }
    if (Array.isArray(entryIds)) {
      for (const id of entryIds.slice(0, 2500)) {
        const eid = String(id || "").trim();
        if (eid) {
          cleanEntryIds.push(eid);
          directIds.push(`${deviceId}:${volumeKey}:${eid}`);
        }
      }
    }
    if (Array.isArray(paths)) {
      for (const p of paths.slice(0, 2500)) {
        const cleanP = String(p || "").trim();
        if (cleanP) {
          cleanPaths.push(cleanP);
          directIds.push(`${deviceId}:${volumeKey}:${cleanP}`);
        }
      }
    }

    if (directIds.length === 0 && cleanEntryIds.length === 0 && cleanPaths.length === 0) {
      return res.status(400).json({ error: "No entries specified for deletion" });
    }

    const cacheCol = await col("file_metadata_cache");
    const orClauses = [];
    if (directIds.length > 0) orClauses.push({ id: { $in: Array.from(new Set(directIds)) } });
    if (cleanEntryIds.length > 0) {
      orClauses.push({
        device_id: String(deviceId),
        volume_key: String(volumeKey),
        entry_id: { $in: Array.from(new Set(cleanEntryIds)) },
      });
    }
    if (cleanPaths.length > 0) {
      orClauses.push({
        device_id: String(deviceId),
        volume_key: String(volumeKey),
        relative_path: { $in: Array.from(new Set(cleanPaths)) },
      });
    }

    const seedDocs = await cacheCol.find({ $or: orClauses }).toArray();
    if (seedDocs.length === 0) {
      return res.json({ ok: true, deletedCount: 0, purgeQueued: false });
    }

    const docsToDelete = await expandFolderDescendants(cacheCol, String(deviceId), String(volumeKey), seedDocs);
    const result = await permanentlyDeleteCacheDocs({
      userId: req.session.userId,
      docsToDelete,
      defaultDeviceId: String(deviceId),
      defaultVolumeKey: String(volumeKey),
      ipAddress: req.ip,
      auditEventType: "E2EE_BATCH_DELETED",
      auditDetails: { volumeKey, requestedCount: Math.max(cleanEntryIds.length, cleanPaths.length, directIds.length) },
    });

    return res.json({
      ok: true,
      deletedCount: result.deletedCount,
      purgeQueued: Boolean(result.purgeQueued),
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Batch delete failed" });
  }
});

router.delete("/", requireAuth, async (req, res) => {
  try {
    const { deviceId, volumeKey = "internal", entryId, path: legacyPath } = req.body || {};
    const targetKey = entryId || legacyPath;
    if (!deviceId || !targetKey) {
      return res.status(400).json({ error: "deviceId and entryId are required" });
    }
    await assertDeviceOwnership(deviceId, req.session.userId);

    const cacheCol = await col("file_metadata_cache");
    const id = `${deviceId}:${volumeKey}:${targetKey}`;
    const existing =
      (await cacheCol.findOne({ id })) ||
      (await cacheCol.findOne({ device_id: deviceId, volume_key: volumeKey, relative_path: String(targetKey) })) ||
      (await cacheCol.findOne({ id: String(targetKey), device_id: deviceId }));

    if (!existing) {
      return res.status(404).json({ error: "Entry not found" });
    }

    // Collect the target entry plus all nested descendants (when deleting a folder)
    const seenIds = new Set([existing.id]);
    const docsToDelete = [existing];
    if (existing.is_dir) {
      const queue = existing.entry_id ? [existing.entry_id] : [];
      while (queue.length > 0) {
        const parentEntryId = queue.shift();
        const children = await cacheCol
          .find({ device_id: deviceId, volume_key: volumeKey, parent_id: parentEntryId })
          .toArray();
        for (const child of children) {
          if (!seenIds.has(child.id)) {
            seenIds.add(child.id);
            docsToDelete.push(child);
            if (child.is_dir && child.entry_id) queue.push(child.entry_id);
          }
        }
      }
      if (existing.relative_path) {
        const escaped = String(existing.relative_path).replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
        const pathChildren = await cacheCol
          .find({
            device_id: deviceId,
            volume_key: volumeKey,
            relative_path: { $regex: `^${escaped}/` },
          })
          .toArray();
        for (const child of pathChildren) {
          if (!seenIds.has(child.id)) {
            seenIds.add(child.id);
            docsToDelete.push(child);
          }
        }
      }
    }

    await permanentlyDeleteCacheDocs({
      userId: req.session.userId,
      docsToDelete,
      defaultDeviceId: deviceId,
      defaultVolumeKey: volumeKey,
      ipAddress: req.ip,
      auditEventType: "E2EE_ENTRY_DELETED",
      auditDetails: { volumeKey, entryId: existing.entry_id || "legacy" },
    });

    return res.json({ ok: true, entryId: existing.entry_id || targetKey, deletedCount: docsToDelete.length });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Failed to delete" });
  }
});

// Zero-knowledge share link creation: server stores ONLY encrypted metadata & wrapped share FEK
router.post("/share", requireAuth, async (req, res) => {
  try {
    const {
      deviceId,
      volumeKey = "internal",
      fileId,
      wrappedShareFek,
      encryptedShareMeta,
      kdfSalt = null,
      authVerifier,
      expiresInHours = 24,
      maxDownloads = 10,
    } = req.body || {};
    if (!deviceId || !fileId || !wrappedShareFek || !encryptedShareMeta || !authVerifier) {
      return res.status(400).json({
        error: "deviceId, fileId, wrappedShareFek, encryptedShareMeta, and authVerifier are required",
      });
    }
    await assertDeviceOwnership(deviceId, req.session.userId);

    const cacheCol = await col("file_metadata_cache");
    const fileDoc = await cacheCol.findOne({ id: `${deviceId}:${volumeKey}:${fileId}` });
    const storagePath = fileDoc?.relative_path || `.cloudora-vault/${fileId}.clde`;

    const token = crypto.randomBytes(24).toString("base64url");
    const hours = Math.min(24 * 30, Math.max(1, Number(expiresInHours) || 24));
    const expiresAt = new Date(Date.now() + hours * 3600 * 1000);

    const sharesCol = await col("shared_links");
    await sharesCol.insertOne({
      token,
      user_id: req.session.userId,
      device_id: deviceId,
      volume_key: volumeKey,
      file_id: String(fileId),
      storage_path: storagePath,
      wrapped_share_fek: String(wrappedShareFek),
      encrypted_share_meta: String(encryptedShareMeta),
      kdf_salt: kdfSalt ? String(kdfSalt) : null,
      auth_verifier: String(authVerifier),
      encryption_version: "e2ee-v1",
      max_downloads: Math.min(100, Math.max(1, Number(maxDownloads) || 10)),
      download_count: 0,
      expires_at: expiresAt,
      revoked_at: null,
      created_at: new Date(),
    });

    await logAudit({
      userId: req.session.userId,
      deviceId,
      eventType: "E2EE_SHARE_CREATED",
      ipAddress: req.ip,
      details: { volumeKey, fileId, expiresAt: expiresAt.toISOString() },
    });

    return res.status(201).json({
      token,
      expiresAt: expiresAt.toISOString(),
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Failed to create share link" });
  }
});

router.get("/shares", requireAuth, async (req, res) => {
  try {
    const sharesCol = await col("shared_links");
    const rows = await sharesCol.find({ user_id: req.session.userId }).sort({ created_at: -1 }).toArray();
    const shares = rows.map((r) => ({
      token: r.token,
      device_id: r.device_id,
      volume_key: r.volume_key,
      file_id: r.file_id || null,
      encrypted_share_meta: r.encrypted_share_meta || null,
      encryption_version: r.encryption_version || "e2ee-v1",
      download_count: r.download_count || 0,
      max_downloads: r.max_downloads || 10,
      expires_at: r.expires_at,
      revoked_at: r.revoked_at,
      created_at: r.created_at,
    }));
    return res.json({ shares });
  } catch {
    return res.status(500).json({ error: "Failed to load shares" });
  }
});

router.delete("/shares/:token", requireAuth, async (req, res) => {
  try {
    const sharesCol = await col("shared_links");
    const result = await sharesCol.updateOne(
      { token: req.params.token, user_id: req.session.userId },
      { $set: { revoked_at: new Date() } }
    );
    if (result.matchedCount === 0) return res.status(404).json({ error: "Share link not found" });
    return res.json({ ok: true });
  } catch {
    return res.status(500).json({ error: "Failed to revoke share link" });
  }
});

export default router;
