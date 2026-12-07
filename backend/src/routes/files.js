import crypto from "crypto";
import { Router } from "express";
import { col } from "../db/mongo.js";
import { requireAuth, requireAuthOrAgentDevice } from "../middleware/auth.js";
import { deleteB2Object } from "../services/b2Storage.js";
import { FilebaseStorageProvider } from "../services/storage/FilebaseStorageProvider.js";
import { logAudit } from "../utils/audit.js";
import { isDeviceConnected, sendDeviceRpc } from "../ws/agentHub.js";
import { broadcastToUser } from "../ws/clientHub.js";
import { MSG } from "../ws/protocol.js";

const router = Router();
const thumbCache = new Map();
const MAX_THUMB_CACHE = 400;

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

function mapCacheRowToDto(r, online) {
  return {
    entryId: r.entry_id || r.relative_path || r.id,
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
    // Legacy read-only fallback fields (never populated for e2ee-v1 entries)
    name: r.encryption_version === "e2ee-v1" ? undefined : r.name,
    relativePath: r.encryption_version === "e2ee-v1" ? undefined : r.relative_path,
    mimeCategory: r.encryption_version === "e2ee-v1" ? undefined : r.mime_category,
    available:
      online ||
      r.storage_backend === "staged" ||
      r.storage_backend === "b2" ||
      r.storage_backend === "hybrid" ||
      Boolean(r.filebase_object_key || r.b2_head_key),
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

    const rows = await cacheCol.find(filter).sort({ is_dir: -1, modified_at: -1 }).toArray();
    const startIdx = (pageNum - 1) * limitNum;
    const paged = rows.slice(startIdx, startIdx + limitNum).map((r) => mapCacheRowToDto(r, online));

    return res.json({
      stale: !online,
      fromCache: true,
      deviceOnline: online,
      volumeKey: String(volumeKey),
      parentId: String(parentId),
      recursive: isRecursive,
      entries: paged,
      totalCount: rows.length,
      hasMore: startIdx + paged.length < rows.length,
      volumeStatus: online ? "writable" : "offline",
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Failed to list files" });
  }
});

// Upload encrypted thumbnail (opaque ciphertext; backend never receives plaintext image)
router.post("/thumbnail", requireAuthOrAgentDevice, async (req, res) => {
  try {
    const { deviceId, volumeKey = "internal", entryId, encryptedThumb } = req.body || {};
    if (!deviceId || !entryId || !encryptedThumb) {
      return res.status(400).json({ error: "deviceId, entryId, and encryptedThumb are required" });
    }
    if (req.authDeviceId && req.authDeviceId !== String(deviceId)) {
      return res.status(403).json({ error: "Device mismatch" });
    }
    await assertDeviceOwnership(String(deviceId), req.authUserId);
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
    return res.status(201).json({ ok: true });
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
    const { deviceId, volumeKey = "internal", items = [] } = req.body || {};
    if (!deviceId || !["internal", "microsd"].includes(String(volumeKey)) || !Array.isArray(items)) {
      return res.status(400).json({ error: "deviceId, valid volumeKey, and items array are required" });
    }
    if (req.authDeviceId && req.authDeviceId !== String(deviceId)) {
      return res.status(403).json({ error: "Device mismatch" });
    }
    await assertDeviceOwnership(String(deviceId), req.authUserId);

    const now = new Date();
    const cacheCol = await col("file_metadata_cache");
    let registered = 0;

    for (const item of items.slice(0, 200)) {
      const entryId = String(item?.entryId || "").trim();
      const parentId = String(item?.parentId || "root").trim() || "root";
      const encryptedMeta = String(item?.encryptedMeta || "").trim();
      const isDir = Boolean(item?.isDir);
      if (!entryId || !encryptedMeta) continue;

      const id = `${deviceId}:${volumeKey}:${entryId}`;
      const modDate = item?.modifiedAt ? new Date(item.modifiedAt) : now;
      const safeMod = Number.isNaN(modDate.getTime()) ? now : modDate;

      if (isDir) {
        await cacheCol.updateOne(
          { id },
          {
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
          { upsert: true }
        );
        registered += 1;
        continue;
      }

      const encVer = String(item?.encryptionVersion || "e2ee-v3");
      const wrappedFek = String(item?.wrappedFek || "").trim();
      const relPath = String(item?.relativePath || `.cloudora-vault/${entryId}.clde3`).trim();
      if (!["e2ee-v1", "e2ee-v2", "e2ee-v3"].includes(encVer) || !wrappedFek) continue;
      if (!relPath.startsWith(".cloudora-vault/") || relPath.includes("..")) {
        return res.status(400).json({ error: "All Agent E2EE file paths must reside inside .cloudora-vault/" });
      }

      await cacheCol.updateOne(
        { id },
        {
          $set: {
            id,
            user_id: req.authUserId,
            device_id: String(deviceId),
            volume_key: String(volumeKey),
            entry_id: entryId,
            parent_id: parentId,
            relative_path: relPath,
            storage_backend: "agent",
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
            stream_header: String(item?.streamHeader || ""),
            encrypted_meta: encryptedMeta,
            cached_at: now,
          },
          $unset: { name: "", parent_path: "", mime_category: "" },
        },
        { upsert: true }
      );
      registered += 1;
    }

    if (registered > 0) {
      const devicesCol = await col("devices");
      await devicesCol.updateOne({ id: String(deviceId) }, { $inc: { catalog_version: 1 } });
      broadcastToUser(req.authUserId, {
        type: "CATALOG_UPDATED",
        deviceId: String(deviceId),
        volumeKey: String(volumeKey),
      });
    }

    return res.status(201).json({ ok: true, registered });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Failed to register E2EE batch" });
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

    const pendingDeletesCol = await col("pending_agent_deletes");
    const agentOnline = isDeviceConnected(deviceId);
    const deleteIds = [];
    const deleteEntryIds = [];

    for (const doc of docsToDelete) {
      deleteIds.push(doc.id);
      if (doc.entry_id) deleteEntryIds.push(doc.entry_id);

      // 1. Delete from Backblaze B2 and Filebase LRU cache
      if (doc.b2_object_key) await deleteB2Object(doc.b2_object_key);
      if (doc.b2_head_key) await deleteB2Object(doc.b2_head_key);
      if (doc.b2_stage_key) await deleteB2Object(doc.b2_stage_key);
      if (doc.filebase_object_key) {
        await new FilebaseStorageProvider().deleteObject(doc.filebase_object_key).catch(() => {});
      }

      // 2. Delete from Redmi Agent (or queue for deletion when Agent reconnects)
      const fallbackVaultPath =
        doc.entry_id && !doc.is_dir
          ? `.cloudora-vault/${doc.entry_id}.${doc.encryption_version === "e2ee-v2" ? "clde2" : "clde"}`
          : "";
      const agentPaths = Array.from(new Set([doc.relative_path, fallbackVaultPath].filter(Boolean)));
      for (const agentPath of agentPaths) {
        const vol = doc.volume_key || volumeKey;
        let sentOk = false;
        if (agentOnline) {
          try {
            await sendDeviceRpc(deviceId, {
              type: MSG.DELETE_FILE,
              volumeKey: vol,
              path: agentPath,
            });
            sentOk = true;
          } catch {
            sentOk = false;
          }
        }
        if (!sentOk) {
          await pendingDeletesCol.updateOne(
            { id: `${deviceId}:${vol}:${agentPath}` },
            {
              $set: {
                id: `${deviceId}:${vol}:${agentPath}`,
                device_id: deviceId,
                volume_key: vol,
                path: agentPath,
                created_at: new Date(),
              },
            },
            { upsert: true }
          );
        }
      }
    }

    // 3. Delete from all MongoDB collections & in-memory caches
    await cacheCol.deleteMany({ id: { $in: deleteIds } });

    const thumbsCol = await col("file_thumbnails");
    await thumbsCol.deleteMany({ id: { $in: deleteIds } });
    for (const delId of deleteIds) {
      thumbCache.delete(delId);
    }

    if (deleteEntryIds.length > 0) {
      const sharesCol = await col("shared_links");
      await sharesCol.deleteMany({ device_id: deviceId, file_id: { $in: deleteEntryIds } });
      const transfersCol = await col("transfers");
      await transfersCol.deleteMany({ device_id: deviceId, file_id: { $in: deleteEntryIds } });
      const jobsCol = await col("delivery_jobs");
      await jobsCol.deleteMany({ dest_device_id: deviceId, file_id: { $in: deleteEntryIds } });
    }

    const devicesCol = await col("devices");
    await devicesCol.updateOne({ id: deviceId }, { $inc: { catalog_version: 1 } });

    await logAudit({
      userId: req.session.userId,
      deviceId,
      eventType: "E2EE_ENTRY_DELETED",
      ipAddress: req.ip,
      details: { volumeKey, entryId: existing.entry_id || "legacy", deletedCount: docsToDelete.length },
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
