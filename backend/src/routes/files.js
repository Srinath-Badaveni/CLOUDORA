import crypto from "crypto";
import argon2 from "argon2";
import { Router } from "express";
import { col } from "../db/mongo.js";
import { requireAuth } from "../middleware/auth.js";
import { logAudit } from "../utils/audit.js";
import { decryptSecret, encryptSecret } from "../utils/cryptoBox.js";
import { isDeviceConnected, requestDeviceIndexSync, sendDeviceRpc } from "../ws/agentHub.js";
import { MSG } from "../ws/protocol.js";

const router = Router();
const thumbCache = new Map();
const MAX_THUMB_CACHE = 400;

function putThumbCache(key, buf) {
  if (thumbCache.has(key)) thumbCache.delete(key);
  thumbCache.set(key, buf);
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

function validateRelativePathParam(p = "") {
  if (
    typeof p !== "string" ||
    p.includes("\0") ||
    p.includes("..") ||
    p.includes("\\")
  ) {
    const err = new Error("Invalid path");
    err.status = 400;
    throw err;
  }
  return p.replace(/^\/+/, "");
}

async function updateMetadataCache(deviceId, volumeKey, parentPath, entries) {
  const cacheCol = await col("file_metadata_cache");
  await cacheCol.deleteMany({
    device_id: deviceId,
    volume_key: volumeKey,
    parent_path: parentPath,
  });

  const now = new Date();
  for (const e of entries) {
    const id = `${deviceId}:${volumeKey}:${e.relativePath}`;
    await cacheCol.updateOne(
      { id },
      {
        $set: {
          id,
          device_id: deviceId,
          volume_key: volumeKey,
          relative_path: e.relativePath,
          parent_path: parentPath,
          name: e.name,
          is_dir: Boolean(e.isDir),
          size: Number(e.size || 0),
          modified_at: e.modifiedAt ? new Date(e.modifiedAt) : now,
          mime_category: e.mimeCategory || "file",
          cached_at: now,
        },
      },
      { upsert: true },
    );
  }
}

function matchesCategory(entry, category = "all") {
  if (!category || category === "all") return true;
  if (entry.isDir) return false;
  if (category === "document") {
    return ["pdf", "text", "document"].includes(entry.mimeCategory);
  }
  return entry.mimeCategory === category;
}

function sortFileEntries(entries, sortBy = "name", sortOrder = "asc") {
  const mult = sortOrder === "desc" ? -1 : 1;
  return [...entries].sort((a, b) => {
    const dirDiff = (a.isDir ? 0 : 1) - (b.isDir ? 0 : 1);
    if (dirDiff !== 0) return dirDiff;
    if (sortBy === "size") return (Number(a.size || 0) - Number(b.size || 0)) * mult;
    if (sortBy === "modifiedAt" || sortBy === "date") {
      return (new Date(a.modifiedAt || 0).getTime() - new Date(b.modifiedAt || 0).getTime()) * mult;
    }
    if (sortBy === "type") {
      return String(a.mimeCategory || "").localeCompare(String(b.mimeCategory || "")) * mult;
    }
    return String(a.name || "").localeCompare(String(b.name || ""), undefined, { sensitivity: "base" }) * mult;
  });
}

async function listRecursiveOnline(deviceId, volumeKey, rootPath, search, category, sortBy, sortOrder) {
  const queue = [rootPath];
  const visited = new Set();
  const collected = [];
  let volumeStatus = "unknown";
  const MAX_DIRS = 250;
  const MAX_FILES = 10000;
  const searchLower = String(search || "").trim().toLowerCase();

  while (queue.length > 0 && visited.size < MAX_DIRS && collected.length < MAX_FILES) {
    const batch = [];
    while (batch.length < 3 && queue.length > 0 && visited.size + batch.length < MAX_DIRS) {
      const next = queue.shift();
      if (!visited.has(next)) {
        visited.add(next);
        batch.push(next);
      }
    }
    if (batch.length === 0) break;

    const results = await Promise.all(
      batch.map((dirPath) =>
        sendDeviceRpc(deviceId, {
          type: MSG.LIST_FILES,
          volumeKey,
          path: dirPath,
          search: "",
          sortBy: "name",
          sortOrder: "asc",
          page: 1,
          pageSize: 500,
        }).then((rpcRes) => ({ dirPath, rpcRes })),
      ),
    );

    for (const { dirPath, rpcRes } of results) {
      if (rpcRes.status !== "ok") {
        const errMsg = rpcRes.error || "Failed to list files";
        if (dirPath === rootPath && /not mounted|not accessible|permission/i.test(errMsg)) {
          return { volumeUnavailable: true, volumeError: errMsg, entries: [], volumeStatus: "permission_required" };
        }
        continue;
      }
      if (rpcRes.volumeStatus) volumeStatus = rpcRes.volumeStatus;
      const dirEntries = rpcRes.entries || [];
      await updateMetadataCache(deviceId, volumeKey, dirPath, dirEntries);

      for (const e of dirEntries) {
        if (e.isDir) {
          if (e.relativePath && !visited.has(e.relativePath)) {
            queue.push(e.relativePath);
          }
        } else if (matchesCategory(e, category)) {
          if (!searchLower || String(e.name || "").toLowerCase().includes(searchLower)) {
            collected.push(e);
            if (collected.length >= MAX_FILES) break;
          }
        }
      }
    }
  }

  return {
    volumeUnavailable: false,
    entries: sortFileEntries(collected, sortBy, sortOrder),
    volumeStatus,
  };
}

router.get("/list", requireAuth, async (req, res) => {
  try {
    const {
      deviceId,
      volumeKey = "internal",
      path = "",
      search = "",
      sortBy = "name",
      sortOrder = "asc",
      page = "1",
      pageSize = "100",
      recursive = "false",
      category = "all",
      forceRefresh = "false",
    } = req.query;
    if (!deviceId || !["internal", "microsd"].includes(volumeKey)) {
      return res
        .status(400)
        .json({
          error: "Valid deviceId and volumeKey (internal|microsd) are required",
        });
    }

    const dev = await assertDeviceOwnership(deviceId, req.session.userId);
    const cleanPath = validateRelativePathParam(String(path));
    const isRecursive = String(recursive) === "true";
    const bypassCache = String(forceRefresh) === "true";
    const online = isDeviceConnected(deviceId);
    const pageNum = Math.max(1, Number(page) || 1);
    const limitNum = Math.min(500, Math.max(1, Number(pageSize) || 100));
    const catalogVersion = Number(dev.catalog_version || 1);
    const etag = `W/"${deviceId}:${volumeKey}:${cleanPath}:${isRecursive}:${category}:${pageNum}:${limitNum}:${sortBy}:${sortOrder}:${search}:${catalogVersion}"`;
    if (!bypassCache && req.headers["if-none-match"] === etag) {
      return res.status(304).end();
    }
    res.set("ETag", etag);
    res.set("Cache-Control", "private, max-age=0, must-revalidate");
    const cacheCol = await col("file_metadata_cache");

    if (isRecursive) {
      const hasIndexed = Boolean(dev.last_indexed_at?.[volumeKey]) ||
        (await cacheCol.countDocuments({ device_id: deviceId, volume_key: volumeKey }, { limit: 1 })) > 0;

      if (!bypassCache && (hasIndexed || !online)) {
        const rows = await cacheCol
          .find({
            device_id: deviceId,
            volume_key: volumeKey,
            is_dir: false,
          })
          .toArray();
        const searchLower = String(search).trim().toLowerCase();
        const prefix = cleanPath ? `${cleanPath}/` : "";
        const allEntries = sortFileEntries(
          rows
            .filter((r) => !prefix || String(r.relative_path || "").startsWith(prefix))
            .filter((r) => !searchLower || String(r.name || "").toLowerCase().includes(searchLower))
            .map((r) => ({
              name: r.name,
              relativePath: r.relative_path,
              volumeKey: r.volume_key,
              isDir: false,
              size: Number(r.size),
              modifiedAt: r.modified_at,
              mimeCategory: r.mime_category,
              available: online,
            }))
            .filter((e) => matchesCategory(e, String(category))),
          String(sortBy),
          String(sortOrder),
        );
        const startIdx = (pageNum - 1) * limitNum;
        const paged = allEntries.slice(startIdx, startIdx + limitNum);
        const lastIndexedMs = dev.last_indexed_at?.[volumeKey] ? new Date(dev.last_indexed_at[volumeKey]).getTime() : 0;
        if (online && Date.now() - lastIndexedMs > 60000) {
          requestDeviceIndexSync(deviceId, volumeKey);
        }
        return res.json({
          stale: !online,
          fromCache: true,
          deviceOnline: online,
          volumeKey,
          path: cleanPath,
          recursive: true,
          entries: paged,
          totalCount: allEntries.length,
          hasMore: startIdx + paged.length < allEntries.length,
          volumeStatus: online ? "writable" : "offline",
        });
      }

      if (online) {
        const rec = await listRecursiveOnline(
          deviceId,
          volumeKey,
          cleanPath,
          String(search),
          String(category),
          String(sortBy),
          String(sortOrder),
        );
        if (rec.volumeUnavailable) {
          return res.json({
            stale: false,
            deviceOnline: true,
            volumeUnavailable: true,
            volumeError: rec.volumeError,
            volumeKey,
            path: cleanPath,
            recursive: true,
            entries: [],
            totalCount: 0,
            hasMore: false,
            volumeStatus: rec.volumeStatus,
          });
        }
        const startIdx = (pageNum - 1) * limitNum;
        const paged = rec.entries.slice(startIdx, startIdx + limitNum);
        requestDeviceIndexSync(deviceId, volumeKey);
        return res.json({
          stale: false,
          deviceOnline: true,
          volumeKey,
          path: cleanPath,
          recursive: true,
          entries: paged,
          totalCount: rec.entries.length,
          hasMore: startIdx + paged.length < rec.entries.length,
          volumeStatus: rec.volumeStatus,
        });
      }
    }

    // Non-recursive cache-first path
    if (!bypassCache && !search && pageNum === 1) {
      const cachedRows = await cacheCol
        .find({
          device_id: deviceId,
          volume_key: volumeKey,
          parent_path: cleanPath,
        })
        .toArray();
      if (cachedRows.length > 0) {
        const entries = sortFileEntries(
          cachedRows.map((r) => ({
            name: r.name,
            relativePath: r.relative_path,
            volumeKey: r.volume_key,
            isDir: Boolean(r.is_dir),
            size: Number(r.size),
            modifiedAt: r.modified_at,
            mimeCategory: r.mime_category,
            available: online,
          })),
          String(sortBy),
          String(sortOrder),
        );
        const newestCacheMs = Math.max(...cachedRows.map((r) => new Date(r.cached_at || 0).getTime()));
        if (online && Date.now() - newestCacheMs > 45000) {
          // Background refresh without blocking the UI
          sendDeviceRpc(deviceId, {
            type: MSG.LIST_FILES,
            volumeKey,
            path: cleanPath,
            search: "",
            sortBy: "name",
            sortOrder: "asc",
            page: 1,
            pageSize: 250,
          })
            .then((rpcRes) => {
              if (rpcRes?.status === "ok") {
                return updateMetadataCache(deviceId, volumeKey, cleanPath, rpcRes.entries || []);
              }
            })
            .catch(() => {});
        }
        return res.json({
          stale: !online,
          fromCache: true,
          deviceOnline: online,
          volumeKey,
          path: cleanPath,
          entries,
          totalCount: entries.length,
          hasMore: false,
          volumeStatus: online ? "writable" : "offline",
        });
      }
    }

    if (isDeviceConnected(deviceId)) {
      const rpcRes = await sendDeviceRpc(deviceId, {
        type: MSG.LIST_FILES,
        volumeKey,
        path: cleanPath,
        search: String(search),
        sortBy: String(sortBy),
        sortOrder: String(sortOrder),
        page: Number(page) || 1,
        pageSize: Number(pageSize) || 100,
      });

      if (rpcRes.status !== "ok") {
        const errMsg = rpcRes.error || "Failed to list files";
        if (/not mounted|not accessible|permission/i.test(errMsg)) {
          return res.json({
            stale: false,
            deviceOnline: true,
            volumeUnavailable: true,
            volumeError: errMsg,
            volumeKey,
            path: cleanPath,
            entries: [],
            totalCount: 0,
            volumeStatus: "permission_required",
          });
        }
        return res
          .status(400)
          .json({ error: errMsg, errorCode: rpcRes.errorCode });
      }

      if (!search && (Number(page) || 1) === 1) {
        await updateMetadataCache(
          deviceId,
          volumeKey,
          cleanPath,
          rpcRes.entries || [],
        );
      }

      return res.json({
        stale: false,
        deviceOnline: true,
        volumeKey,
        path: rpcRes.path ?? cleanPath,
        entries: rpcRes.entries || [],
        totalCount: rpcRes.totalCount || 0,
        volumeStatus: rpcRes.volumeStatus || "unknown",
      });
    }

    const rows = await cacheCol
      .find({
        device_id: deviceId,
        volume_key: volumeKey,
        parent_path: cleanPath,
      })
      .sort({ is_dir: -1, name: 1 })
      .toArray();

    const searchLower = String(search).trim().toLowerCase();
    const entries = rows
      .filter((r) => !searchLower || r.name.toLowerCase().includes(searchLower))
      .map((r) => ({
        name: r.name,
        relativePath: r.relative_path,
        volumeKey: r.volume_key,
        isDir: r.is_dir,
        size: Number(r.size),
        modifiedAt: r.modified_at,
        mimeCategory: r.mime_category,
        available: false,
      }));

    return res.json({
      stale: true,
      deviceOnline: false,
      volumeKey,
      path: cleanPath,
      entries,
      totalCount: entries.length,
      volumeStatus: "offline",
    });
  } catch (err) {
    return res
      .status(err.status || 500)
      .json({ error: err.message || "Failed to list files" });
  }
});

router.get("/thumbnail", requireAuth, async (req, res) => {
  try {
    const { deviceId, volumeKey = "internal", path = "" } = req.query;
    if (!deviceId || !["internal", "microsd"].includes(volumeKey) || !path) {
      return res.status(400).json({ error: "deviceId, volumeKey, and path are required" });
    }
    await assertDeviceOwnership(String(deviceId), req.session.userId);
    const cleanPath = validateRelativePathParam(String(path));
    const cacheKey = `${deviceId}:${volumeKey}:${cleanPath}`;
    const cached = thumbCache.get(cacheKey);
    if (cached) {
      res.set("Cache-Control", "private, max-age=86400");
      return res.type("image/jpeg").send(cached);
    }

    const thumbsCol = await col("file_thumbnails");
    const dbThumb = await thumbsCol.findOne({ id: cacheKey });
    if (dbThumb?.data_base64) {
      const buf = Buffer.from(dbThumb.data_base64, "base64");
      putThumbCache(cacheKey, buf);
      res.set("Cache-Control", "private, max-age=86400");
      return res.type(dbThumb.mime_type || "image/jpeg").send(buf);
    }

    if (!isDeviceConnected(String(deviceId))) {
      return res.status(503).json({ error: "Device is offline" });
    }

    const rpcRes = await sendDeviceRpc(
      String(deviceId),
      {
        type: MSG.GET_THUMBNAIL,
        volumeKey: String(volumeKey),
        path: cleanPath,
        maxSize: 240,
      },
      15000,
    );

    if (rpcRes.status !== "ok" || !rpcRes.dataBase64) {
      return res.status(404).json({ error: rpcRes.error || "Thumbnail unavailable" });
    }

    const mimeType = rpcRes.mimeType || "image/jpeg";
    const buf = Buffer.from(rpcRes.dataBase64, "base64");
    putThumbCache(cacheKey, buf);
    await thumbsCol.updateOne(
      { id: cacheKey },
      {
        $set: {
          id: cacheKey,
          device_id: String(deviceId),
          volume_key: String(volumeKey),
          relative_path: cleanPath,
          mime_type: mimeType,
          data_base64: rpcRes.dataBase64,
          updated_at: new Date(),
        },
      },
      { upsert: true },
    );
    res.set("Cache-Control", "private, max-age=86400");
    return res.type(mimeType).send(buf);
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || "Thumbnail failed" });
  }
});

router.get("/recent", requireAuth, async (req, res) => {
  try {
    const devicesCol = await col("devices");
    const userDevices = await devicesCol
      .find({ user_id: req.session.userId })
      .toArray();
    const deviceMap = new Map(userDevices.map((d) => [d.id, d.device_name]));
    const deviceIds = Array.from(deviceMap.keys());

    if (deviceIds.length === 0) {
      return res.json({ files: [] });
    }

    const cacheCol = await col("file_metadata_cache");
    const allRows = await cacheCol
      .find({ is_dir: false })
      .sort({ modified_at: -1 })
      .limit(30)
      .toArray();
    const files = allRows
      .filter((r) => deviceMap.has(r.device_id))
      .slice(0, 12)
      .map((r) => ({
        deviceId: r.device_id,
        deviceName: deviceMap.get(r.device_id),
        volumeKey: r.volume_key,
        relativePath: r.relative_path,
        name: r.name,
        size: Number(r.size),
        modifiedAt: r.modified_at,
        mimeCategory: r.mime_category,
        available: isDeviceConnected(r.device_id),
      }));

    return res.json({ files });
  } catch {
    return res.status(500).json({ error: "Failed to load recent files" });
  }
});

router.post("/folder", requireAuth, async (req, res) => {
  try {
    const {
      deviceId,
      volumeKey = "internal",
      parentPath = "",
      name,
    } = req.body || {};
    if (!deviceId || !name)
      return res.status(400).json({ error: "deviceId and name are required" });
    await assertDeviceOwnership(deviceId, req.session.userId);
    const cleanParent = validateRelativePathParam(parentPath);

    const rpcRes = await sendDeviceRpc(deviceId, {
      type: MSG.CREATE_FOLDER,
      volumeKey,
      parentPath: cleanParent,
      name: String(name),
    });
    if (rpcRes.status !== "ok") {
      return res
        .status(400)
        .json({ error: rpcRes.error || "Failed to create folder" });
    }

    await logAudit({
      userId: req.session.userId,
      deviceId,
      eventType: "FOLDER_CREATED",
      ipAddress: req.ip,
      details: { volumeKey, path: rpcRes.relativePath },
    });

    return res.status(201).json(rpcRes);
  } catch (err) {
    return res
      .status(err.status || 500)
      .json({ error: err.message || "Failed to create folder" });
  }
});

router.post("/rename", requireAuth, async (req, res) => {
  try {
    const { deviceId, volumeKey = "internal", path, newName } = req.body || {};
    if (!deviceId || !path || !newName) {
      return res
        .status(400)
        .json({ error: "deviceId, path, and newName are required" });
    }
    await assertDeviceOwnership(deviceId, req.session.userId);
    const cleanPath = validateRelativePathParam(path);

    const rpcRes = await sendDeviceRpc(deviceId, {
      type: MSG.RENAME_FILE,
      volumeKey,
      path: cleanPath,
      newName: String(newName),
    });
    if (rpcRes.status !== "ok") {
      return res
        .status(400)
        .json({ error: rpcRes.error || "Failed to rename" });
    }

    await logAudit({
      userId: req.session.userId,
      deviceId,
      eventType: "FILE_RENAMED",
      ipAddress: req.ip,
      details: { volumeKey, oldPath: cleanPath, newPath: rpcRes.newPath },
    });

    return res.json(rpcRes);
  } catch (err) {
    return res
      .status(err.status || 500)
      .json({ error: err.message || "Failed to rename" });
  }
});

router.post("/move", requireAuth, async (req, res) => {
  try {
    const {
      deviceId,
      volumeKey = "internal",
      sourcePath,
      targetDirPath = "",
    } = req.body || {};
    if (!deviceId || !sourcePath) {
      return res
        .status(400)
        .json({ error: "deviceId and sourcePath are required" });
    }
    await assertDeviceOwnership(deviceId, req.session.userId);
    const cleanSource = validateRelativePathParam(sourcePath);
    const cleanTarget = validateRelativePathParam(targetDirPath);

    const rpcRes = await sendDeviceRpc(deviceId, {
      type: MSG.MOVE_FILE,
      volumeKey,
      sourcePath: cleanSource,
      targetDirPath: cleanTarget,
    });
    if (rpcRes.status !== "ok") {
      return res.status(400).json({ error: rpcRes.error || "Failed to move" });
    }

    await logAudit({
      userId: req.session.userId,
      deviceId,
      eventType: "FILE_MOVED",
      ipAddress: req.ip,
      details: { volumeKey, oldPath: cleanSource, newPath: rpcRes.newPath },
    });

    return res.json(rpcRes);
  } catch (err) {
    return res
      .status(err.status || 500)
      .json({ error: err.message || "Failed to move" });
  }
});

router.delete("/", requireAuth, async (req, res) => {
  try {
    const { deviceId, volumeKey = "internal", path } = req.body || {};
    if (!deviceId || !path) {
      return res.status(400).json({ error: "deviceId and path are required" });
    }
    await assertDeviceOwnership(deviceId, req.session.userId);
    const cleanPath = validateRelativePathParam(path);

    const rpcRes = await sendDeviceRpc(deviceId, {
      type: MSG.DELETE_FILE,
      volumeKey,
      path: cleanPath,
    });
    if (rpcRes.status !== "ok") {
      return res
        .status(400)
        .json({ error: rpcRes.error || "Failed to delete" });
    }

    const cacheCol = await col("file_metadata_cache");
    await cacheCol.deleteMany({
      device_id: deviceId,
      volume_key: volumeKey,
      $or: [
        { relative_path: cleanPath },
        {
          relative_path: {
            $regex: `^${cleanPath.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}/`,
          },
        },
      ],
    });

    await logAudit({
      userId: req.session.userId,
      deviceId,
      eventType: "FILE_DELETED",
      ipAddress: req.ip,
      details: { volumeKey, path: cleanPath },
    });

    return res.json(rpcRes);
  } catch (err) {
    return res
      .status(err.status || 500)
      .json({ error: err.message || "Failed to delete" });
  }
});

router.post("/share", requireAuth, async (req, res) => {
  try {
    const {
      deviceId,
      volumeKey = "internal",
      path,
      fileName,
      expiresInHours = 24,
      passcode,
      maxDownloads = 10,
    } = req.body || {};
    if (!deviceId || !path || !fileName) {
      return res
        .status(400)
        .json({ error: "deviceId, path, and fileName are required" });
    }
    await assertDeviceOwnership(deviceId, req.session.userId);
    const cleanPath = validateRelativePathParam(path);
    const token = crypto.randomBytes(24).toString("base64url");
    const hours = Math.min(24 * 30, Math.max(1, Number(expiresInHours) || 24));
    const expiresAt = new Date(Date.now() + hours * 3600 * 1000);

    const rawPasscode =
      typeof passcode === "string" && passcode.trim().length >= 4
        ? passcode.trim()
        : crypto.randomBytes(6).toString("base64url");
    const passcodeHash = await argon2.hash(rawPasscode, {
      type: argon2.argon2id,
      memoryCost: 19456,
      timeCost: 2,
      parallelism: 1,
    });

    const sharesCol = await col("shared_links");
    await sharesCol.insertOne({
      token,
      user_id: req.session.userId,
      device_id: deviceId,
      volume_key: volumeKey,
      relative_path_enc: encryptSecret(cleanPath),
      file_name_enc: encryptSecret(String(fileName)),
      passcode_hash: passcodeHash,
      max_downloads: Math.min(100, Math.max(1, Number(maxDownloads) || 10)),
      download_count: 0,
      expires_at: expiresAt,
      revoked_at: null,
      created_at: new Date(),
    });

    await logAudit({
      userId: req.session.userId,
      deviceId,
      eventType: "SHARE_LINK_CREATED",
      ipAddress: req.ip,
      details: {
        volumeKey,
        expiresAt: expiresAt.toISOString(),
        encrypted: true,
      },
    });

    return res.status(201).json({
      token,
      passcode: rawPasscode,
      expiresAt: expiresAt.toISOString(),
    });
  } catch (err) {
    return res
      .status(err.status || 500)
      .json({ error: err.message || "Failed to create share link" });
  }
});

router.get("/shares", requireAuth, async (req, res) => {
  try {
    const sharesCol = await col("shared_links");
    const rows = await sharesCol
      .find({ user_id: req.session.userId })
      .sort({ created_at: -1 })
      .toArray();
    const shares = rows.map((r) => ({
      token: r.token,
      device_id: r.device_id,
      volume_key: r.volume_key,
      file_name: r.file_name_enc
        ? decryptSecret(r.file_name_enc)
        : r.file_name || "Encrypted File",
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
      { $set: { revoked_at: new Date() } },
    );
    if (result.matchedCount === 0)
      return res.status(404).json({ error: "Share link not found" });
    return res.json({ ok: true });
  } catch {
    return res.status(500).json({ error: "Failed to revoke share link" });
  }
});

export default router;
