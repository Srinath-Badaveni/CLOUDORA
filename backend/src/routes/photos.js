import { Router } from 'express';
import { col } from '../db/mongo.js';
import { requireAuth, requireAuthOrAgentDevice } from '../middleware/auth.js';
import { isDeviceConnected } from '../ws/agentHub.js';
import { mapCacheRowToDto, permanentlyDeleteCacheDocs } from './files.js';
import {
  buildMemoriesForUser,
  buildUserCacheOwnerFilter,
  buildYearlyHighlightsForUser,
  createAlbumId,
  deduplicateAssetRows,
  extractDateBuckets,
  getCachedTimelineMonths,
  invalidateUserPhotoCaches,
  normalizeAssetForTimeline,
  sanitizeCaptureDate,
  setCachedTimelineMonths,
} from '../services/photosService.js';
import { recordActivityEvent } from '../services/intelligence/activityService.js';
import { recordPreferenceSignal } from '../services/intelligence/preferenceService.js';

const router = Router();

function encodeCursor(obj) {
  return Buffer.from(JSON.stringify(obj), 'utf8').toString('base64url');
}

function decodeCursor(raw) {
  if (!raw) return null;
  try {
    return JSON.parse(Buffer.from(String(raw), 'base64url').toString('utf8'));
  } catch {
    return null;
  }
}

async function getUserDeviceOnlineMap(userId) {
  const devCol = await col('devices');
  const devs = await devCol.find({ user_id: userId }).toArray();
  const map = new Map();
  for (const d of devs) {
    map.set(d.id, isDeviceConnected(d.id) || d.status === 'online');
  }
  return map;
}

function mapDocWithDeviceMap(doc, deviceOnlineMap) {
  const online = Boolean(deviceOnlineMap.get(doc.device_id));
  const dto = mapCacheRowToDto(doc, online);
  const norm = normalizeAssetForTimeline(doc);
  return {
    ...dto,
    deviceId: doc.device_id,
    mediaKind: norm.media_kind,
    takenAt: new Date(norm.taken_at).toISOString(),
    uploadedAt: new Date(norm.uploaded_at).toISOString(),
    captureYear: norm.capture_year,
    captureMonth: norm.capture_month,
    captureDay: norm.capture_day,
    isFavorite: Boolean(doc.is_favorite),
    isArchived: Boolean(doc.is_archived),
    isDeleted: Boolean(doc.is_deleted),
    isScreenshot: Boolean(doc.is_screenshot),
    width: doc.width ? Number(doc.width) : undefined,
    height: doc.height ? Number(doc.height) : undefined,
    durationMs: doc.duration_ms ? Number(doc.duration_ms) : undefined,
  };
}

// GET /api/photos/timeline — Cursor-paginated chronological gallery
router.get('/timeline', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const {
      cursor = '',
      limit = '60',
      sort = 'taken_desc', // taken_desc | taken_asc | added_desc
      kind = 'all', // all | photo | video | document
      favorite = '',
      archived = 'exclude', // exclude | only | include
      screenshot = '',
      deleted = 'exclude', // exclude | only
      year = '',
      month = '',
      fromDate = '',
      toDate = '',
      deviceId = '',
      dedup = 'true',
    } = req.query;

    const limitNum = Math.min(500, Math.max(1, Number(limit) || 60));
    const includeUnclassified = String(req.query.includeUnclassified || '') === '1' || String(req.query.includeUnclassified || '') === 'true';
    const parsedCursor = decodeCursor(cursor);
    const cacheCol = await col('file_metadata_cache');
    const deviceOnlineMap = await getUserDeviceOnlineMap(userId);
    const userDeviceIds = Array.from(deviceOnlineMap.keys());
    const ownerFilter = buildUserCacheOwnerFilter(userId, userDeviceIds);

    const filter = {
      ...ownerFilter,
      is_dir: false,
      is_thumb_pack: { $ne: true },
      parent_id: { $ne: '__system' },
      ...(deviceId ? { device_id: String(deviceId) } : {}),
      ...(String(deleted) === 'only' ? { is_deleted: true } : { is_deleted: { $ne: true } }),
      ...(String(archived) === 'only'
        ? { is_archived: true }
        : String(archived) === 'include'
        ? {}
        : { is_archived: { $ne: true } }),
      ...(String(favorite) === 'true' ? { is_favorite: true } : {}),
      ...(String(screenshot) === 'true' ? { is_screenshot: true } : {}),
      ...(year && Number.isFinite(Number(year)) ? { capture_year: Number(year) } : {}),
      ...(month && /^\d{4}-\d{2}$/.test(String(month)) ? { capture_month: String(month) } : {}),
    };

    const sortKey = String(sort);
    const dbSort =
      sortKey === 'taken_asc'
        ? { taken_at: 1, modified_at: 1, id: 1 }
        : sortKey === 'added_desc'
        ? { uploaded_at: -1, cached_at: -1, modified_at: -1, id: -1 }
        : { taken_at: -1, modified_at: -1, id: -1 };

    // Push media_kind into MongoDB filter when exact so 100k+ item galleries use the compound index
    if (kind && kind !== 'all' && !includeUnclassified) {
      const k = String(kind).toLowerCase();
      if (k === 'photo' || k === 'video') {
        filter.media_kind = k;
      } else if (k === 'media') {
        filter.media_kind = { $in: ['photo', 'video'] };
      }
    }

    const cursorOffset = parsedCursor && typeof parsedCursor.offset === 'number' ? Math.max(0, parsedCursor.offset) : 0;
    const windowLimit = Math.min(2000, Math.max(limitNum * 3, limitNum + 120));
    const rawRows = await cacheCol.find(filter).sort(dbSort).skip(cursorOffset).limit(windowLimit).toArray();

    let items = rawRows.map(normalizeAssetForTimeline);

    if (kind && kind !== 'all') {
      const k = String(kind).toLowerCase();
      items = items.filter((d) => {
        if (includeUnclassified && d.media_kind === 'other' && !d.media_kind_explicit && d.encryption_version && d.encryption_version !== 'legacy') {
          return true;
        }
        if (k === 'media') return d.media_kind === 'photo' || d.media_kind === 'video';
        if (k === 'document') {
          return d.media_kind === 'document' || ['pdf', 'document', 'text', 'spreadsheet'].includes(String(d.mime_category || '').toLowerCase());
        }
        return d.media_kind === k;
      });
    }

    if (fromDate) {
      const fromMs = new Date(String(fromDate)).getTime();
      if (Number.isFinite(fromMs)) {
        items = items.filter((d) => new Date(d.taken_at).getTime() >= fromMs);
      }
    }
    if (toDate) {
      const toMs = new Date(String(toDate)).getTime();
      if (Number.isFinite(toMs)) {
        items = items.filter((d) => new Date(d.taken_at).getTime() <= toMs);
      }
    }

    if (String(dedup) !== 'false') {
      items = deduplicateAssetRows(items);
    }

    items.sort((a, b) => {
      if (sortKey === 'taken_asc') {
        const diff = new Date(a.taken_at).getTime() - new Date(b.taken_at).getTime();
        return diff !== 0 ? diff : String(a.id).localeCompare(String(b.id));
      }
      if (sortKey === 'added_desc') {
        const diff = new Date(b.uploaded_at).getTime() - new Date(a.uploaded_at).getTime();
        return diff !== 0 ? diff : String(b.id).localeCompare(String(a.id));
      }
      const diff = new Date(b.taken_at).getTime() - new Date(a.taken_at).getTime();
      return diff !== 0 ? diff : String(b.id).localeCompare(String(a.id));
    });

    const slice = items.slice(0, limitNum);
    const nextOffset = cursorOffset + rawRows.length;
    const hasMore = rawRows.length >= windowLimit || slice.length < items.length;

    return res.json({
      items: slice.map((d) => mapDocWithDeviceMap(d, deviceOnlineMap)),
      nextCursor: hasMore ? encodeCursor({ offset: nextOffset }) : null,
      hasMore,
      total: cursorOffset + items.length,
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to load photo timeline' });
  }
});

// GET /api/photos/timeline/months — Fast year/month counts for scrollbar scrubber
router.get('/timeline/months', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const cached = getCachedTimelineMonths(userId);
    if (cached) {
      return res.json(cached);
    }
    const deviceOnlineMap = await getUserDeviceOnlineMap(userId);
    const ownerFilter = buildUserCacheOwnerFilter(userId, Array.from(deviceOnlineMap.keys()));
    const cacheCol = await col('file_metadata_cache');
    const rawRows = await cacheCol
      .find({
        ...ownerFilter,
        is_dir: false,
        is_thumb_pack: { $ne: true },
        parent_id: { $ne: '__system' },
        is_deleted: { $ne: true },
        is_archived: { $ne: true },
      })
      .project({
        id: 1,
        entry_id: 1,
        integrity_hash: 1,
        relative_path: 1,
        name: 1,
        vault_id: 1,
        mime_category: 1,
        media_kind: 1,
        taken_at: 1,
        modified_at: 1,
        cached_at: 1,
        uploaded_at: 1,
        capture_year: 1,
        capture_month: 1,
        capture_day: 1,
        tz_offset_minutes: 1,
        drive_head_id: 1,
        video_cache_file_id: 1,
        video_cache_key: 1,
        b2_head_key: 1,
        duration_ms: 1,
        drive_thumb_id: 1,
        thumb_pack_drive_id: 1,
        has_thumbnail: 1,
        plain_size: 1,
        size: 1,
        drive_file_id: 1,
        device_id: 1,
      })
      .toArray();
    const items = deduplicateAssetRows(rawRows)
      .map(normalizeAssetForTimeline)
      .filter((d) => d.media_kind === 'photo' || d.media_kind === 'video');

    const map = new Map();
    for (const d of items) {
      if (!map.has(d.capture_month)) {
        map.set(d.capture_month, { year: d.capture_year, month: d.capture_month, count: 0, photoCount: 0, videoCount: 0 });
      }
      const entry = map.get(d.capture_month);
      entry.count++;
      if (d.media_kind === 'video') entry.videoCount++;
      else entry.photoCount++;
    }
    const months = Array.from(map.values()).sort((a, b) => (b.month > a.month ? 1 : -1));
    const payload = { months, total: items.length };
    setCachedTimelineMonths(userId, payload);
    return res.json(payload);
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load timeline months' });
  }
});

// POST /api/photos/backfill-kinds — Persist client-decrypted zero-knowledge media kind & capture dates
router.post('/backfill-kinds', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const updates = Array.isArray(req.body?.updates) ? req.body.updates : [];
    if (updates.length === 0) return res.json({ ok: true, updated: 0 });

    const deviceOnlineMap = await getUserDeviceOnlineMap(userId);
    const ownerFilter = buildUserCacheOwnerFilter(userId, Array.from(deviceOnlineMap.keys()));
    const cacheCol = await col('file_metadata_cache');
    const tzOffsetMinutes = req.body?.tzOffsetMinutes ?? null;
    const ops = [];

    for (const u of updates.slice(0, 200)) {
      const entryId = String(u?.entryId || '').trim();
      const mk = String(u?.mediaKind || '').toLowerCase();
      if (!entryId || !['photo', 'video', 'document', 'other'].includes(mk)) continue;
      const setFields = {
        user_id: userId,
        media_kind: mk,
        media_kind_explicit: true,
        updated_at: new Date(),
      };
      if (u?.takenAt) {
        const safe = sanitizeCaptureDate(u.takenAt);
        const buckets = extractDateBuckets(safe, tzOffsetMinutes);
        setFields.taken_at = safe;
        setFields.capture_year = buckets.year;
        setFields.capture_month = buckets.month;
        setFields.capture_day = buckets.day;
      }
      if (u?.isScreenshot !== undefined) setFields.is_screenshot = Boolean(u.isScreenshot);
      if (Number(u?.width) > 0) setFields.width = Math.trunc(Number(u.width));
      if (Number(u?.height) > 0) setFields.height = Math.trunc(Number(u.height));
      if (Number(u?.durationMs) >= 0) setFields.duration_ms = Math.trunc(Number(u.durationMs));
      ops.push({
        updateOne: {
          filter: { ...ownerFilter, entry_id: entryId },
          update: { $set: setFields },
        },
      });
    }

    if (ops.length > 0) {
      await cacheCol.bulkWrite(ops, { ordered: false });
      await invalidateUserPhotoCaches(userId);
    }
    return res.json({ ok: true, updated: ops.length });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to backfill media kinds' });
  }
});

// PATCH /api/photos/:entryId/flags — Update favorite, archive, capture date, screenshot, dimensions
router.patch('/:entryId/flags', requireAuthOrAgentDevice, async (req, res) => {
  try {
    const userId = req.authUserId;
    const entryId = String(req.params.entryId || '').trim();
    if (!entryId) return res.status(400).json({ error: 'entryId is required' });

    const { isFavorite, isArchived, takenAt, mediaKind, isScreenshot, width, height, durationMs, tzOffsetMinutes } = req.body || {};
    const updateSet = { updated_at: new Date() };
    if (isFavorite !== undefined) updateSet.is_favorite = Boolean(isFavorite);
    if (isArchived !== undefined) updateSet.is_archived = Boolean(isArchived);
    if (isScreenshot !== undefined) updateSet.is_screenshot = Boolean(isScreenshot);
    if (mediaKind && ['photo', 'video', 'document', 'other'].includes(String(mediaKind))) {
      updateSet.media_kind = String(mediaKind);
    }
    if (width !== undefined && Number(width) > 0) updateSet.width = Math.trunc(Number(width));
    if (height !== undefined && Number(height) > 0) updateSet.height = Math.trunc(Number(height));
    if (durationMs !== undefined && Number(durationMs) >= 0) updateSet.duration_ms = Math.trunc(Number(durationMs));
    if (takenAt !== undefined) {
      const safe = sanitizeCaptureDate(takenAt);
      const buckets = extractDateBuckets(safe, tzOffsetMinutes);
      updateSet.taken_at = safe;
      updateSet.capture_year = buckets.year;
      updateSet.capture_month = buckets.month;
      updateSet.capture_day = buckets.day;
    }

    const cacheCol = await col('file_metadata_cache');
    const result = await cacheCol.updateMany({ user_id: userId, entry_id: entryId }, { $set: updateSet });
    if (result.matchedCount === 0) {
      return res.status(404).json({ error: 'Media item not found' });
    }
    await invalidateUserPhotoCaches(userId);
    return res.json({ ok: true, entryId, matched: result.matchedCount });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to update media flags' });
  }
});

// POST /api/photos/batch-flags — Batch favorite / archive / soft-delete / restore
router.post('/batch-flags', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const { entryIds = [], isFavorite, isArchived, isDeleted } = req.body || {};
    if (!Array.isArray(entryIds) || entryIds.length === 0) {
      return res.status(400).json({ error: 'entryIds array is required' });
    }
    const cleanIds = entryIds.slice(0, 2500).map((id) => String(id).trim()).filter(Boolean);
    const updateSet = { updated_at: new Date() };
    if (isFavorite !== undefined) updateSet.is_favorite = Boolean(isFavorite);
    if (isArchived !== undefined) updateSet.is_archived = Boolean(isArchived);
    if (isDeleted !== undefined) {
      updateSet.is_deleted = Boolean(isDeleted);
      updateSet.deleted_at = isDeleted ? new Date() : null;
    }

    const cacheCol = await col('file_metadata_cache');
    const result = await cacheCol.updateMany(
      { user_id: userId, entry_id: { $in: cleanIds } },
      { $set: updateSet }
    );
    await invalidateUserPhotoCaches(userId);
    if (isDeleted !== undefined) {
      recordActivityEvent({
        userId,
        category: isDeleted ? 'deletion' : 'restoration',
        action: isDeleted ? 'trash_moved' : 'restored',
        itemCount: cleanIds.length,
        status: 'ok',
      }).catch(() => {});
    } else if (isFavorite) {
      recordPreferenceSignal(userId, { group: 'media_kinds', key: 'favorite_marked', delta: 0.1 }).catch(() => {});
    }
    return res.json({ ok: true, updated: result.modifiedCount });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to update batch flags' });
  }
});

// POST /api/photos/restore — Restore soft-deleted media
router.post('/restore', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const { entryIds = [] } = req.body || {};
    if (!Array.isArray(entryIds) || entryIds.length === 0) {
      return res.status(400).json({ error: 'entryIds array is required' });
    }
    const cleanIds = entryIds.slice(0, 2500).map((id) => String(id).trim()).filter(Boolean);
    const cacheCol = await col('file_metadata_cache');
    const result = await cacheCol.updateMany(
      { user_id: userId, entry_id: { $in: cleanIds } },
      { $set: { is_deleted: false, deleted_at: null, updated_at: new Date() } }
    );
    await invalidateUserPhotoCaches(userId);
    recordActivityEvent({
      userId,
      category: 'restoration',
      action: 'items_restored',
      itemCount: cleanIds.length,
      status: 'ok',
    }).catch(() => {});
    return res.json({ ok: true, restored: result.modifiedCount });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to restore items' });
  }
});

// POST /api/photos/trash/empty — Permanently delete selected or all items in Trash across device & clouds
router.post('/trash/empty', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const { entryIds = [] } = req.body || {};
    const hasSpecific = Array.isArray(entryIds) && entryIds.length > 0;
    const cleanIds = hasSpecific
      ? entryIds.slice(0, 2500).map((id) => String(id).trim()).filter(Boolean)
      : [];

    const cacheCol = await col('file_metadata_cache');
    const query = hasSpecific
      ? { user_id: userId, is_deleted: true, entry_id: { $in: cleanIds } }
      : { user_id: userId, is_deleted: true };

    const docsToDelete = await cacheCol.find(query).toArray();
    if (docsToDelete.length === 0) {
      return res.json({ ok: true, deleted: 0 });
    }

    const result = await permanentlyDeleteCacheDocs({
      userId,
      docsToDelete,
      ipAddress: req.ip,
      auditEventType: 'TRASH_EMPTY',
      auditDetails: { scope: hasSpecific ? 'selected' : 'all' },
    });
    return res.json({ ok: true, deleted: result.deletedCount, purgeQueued: Boolean(result.purgeQueued) });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to clear trash' });
  }
});

// =========================================================================
// Collections & Albums (/api/photos/collections)
// =========================================================================

router.get('/collections', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const [cacheCol, colsCol, itemsCol, deviceOnlineMap] = await Promise.all([
      col('file_metadata_cache'),
      col('collections'),
      col('collection_items'),
      getUserDeviceOnlineMap(userId),
    ]);

    const ownerFilter = buildUserCacheOwnerFilter(userId, Array.from(deviceOnlineMap.keys()));

    const allFiles = deduplicateAssetRows(
      await cacheCol.find({ ...ownerFilter, is_dir: false }).toArray()
    ).map(normalizeAssetForTimeline);

    const activeFiles = allFiles.filter((d) => !d.is_deleted && !d.is_archived);
    const smart = {
      allPhotos: activeFiles.filter((d) => d.media_kind === 'photo').length,
      favorites: activeFiles.filter((d) => d.is_favorite).length,
      recentlyAdded: Math.min(activeFiles.length, 50),
      videos: activeFiles.filter((d) => d.media_kind === 'video').length,
      screenshots: activeFiles.filter((d) => d.is_screenshot).length,
      documents: activeFiles.filter((d) => d.media_kind === 'document').length,
      archived: allFiles.filter((d) => !d.is_deleted && d.is_archived).length,
      trash: allFiles.filter((d) => d.is_deleted).length,
    };

    const albums = await colsCol.find({ user_id: userId }).sort({ updated_at: -1 }).toArray();
    const activeEntryMap = new Map(
      allFiles.filter((d) => !d.is_deleted).map((d) => [String(d.entry_id), d])
    );

    const allLinks = await itemsCol.find({ user_id: userId }).toArray();
    const itemsByAlbum = new Map();
    for (const link of allLinks) {
      if (!activeEntryMap.has(String(link.entry_id))) continue;
      if (!itemsByAlbum.has(link.collection_id)) itemsByAlbum.set(link.collection_id, []);
      itemsByAlbum.get(link.collection_id).push(link);
    }

    const albumDtos = albums.map((a) => {
      const links = itemsByAlbum.get(a.id) || [];
      const uniqueEntryIds = Array.from(new Set(links.map((l) => String(l.entry_id))));
      const coverEntryId = a.cover_entry_id && activeEntryMap.has(a.cover_entry_id)
        ? a.cover_entry_id
        : uniqueEntryIds[0] || null;
      const coverDoc = coverEntryId ? activeEntryMap.get(coverEntryId) : null;
      return {
        id: a.id,
        title: a.title || '',
        encryptedTitle: a.encrypted_title || null,
        sortOrder: a.sort_order || 'taken_desc',
        isExcludedFromMemories: Boolean(a.is_excluded_from_memories),
        mediaCount: uniqueEntryIds.length,
        coverItem: coverDoc ? mapDocWithDeviceMap(coverDoc, deviceOnlineMap) : null,
        createdAt: a.created_at,
        updatedAt: a.updated_at,
      };
    });

    return res.json({ smart, albums: albumDtos });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load collections' });
  }
});

router.post('/collections', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const { title = '', encryptedTitle = null, coverEntryId = null, sortOrder = 'taken_desc', isExcludedFromMemories = false } = req.body || {};
    if (!title && !encryptedTitle) {
      return res.status(400).json({ error: 'Album title or encryptedTitle is required' });
    }
    const now = new Date();
    const id = createAlbumId();
    const colDoc = {
      id,
      user_id: userId,
      title: encryptedTitle ? '' : String(title).trim(),
      encrypted_title: encryptedTitle ? String(encryptedTitle) : null,
      cover_entry_id: coverEntryId ? String(coverEntryId) : null,
      sort_order: String(sortOrder || 'taken_desc'),
      is_excluded_from_memories: Boolean(isExcludedFromMemories),
      created_at: now,
      updated_at: now,
    };
    const colsCol = await col('collections');
    await colsCol.insertOne(colDoc);
    recordActivityEvent({
      userId,
      category: 'album',
      action: 'album_created',
      itemCount: 1,
      status: 'ok',
      summary: { albumId: colDoc.id },
    }).catch(() => {});
    return res.status(201).json({
      ok: true,
      album: {
        id,
        title: colDoc.title,
        encryptedTitle: colDoc.encrypted_title,
        sortOrder: colDoc.sort_order,
        isExcludedFromMemories: colDoc.is_excluded_from_memories,
        mediaCount: 0,
        coverItem: null,
        createdAt: now,
        updatedAt: now,
      },
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to create album' });
  }
});

router.patch('/collections/:id', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const id = String(req.params.id || '').trim();
    const { title, encryptedTitle, coverEntryId, sortOrder, isExcludedFromMemories } = req.body || {};
    const updateSet = { updated_at: new Date() };
    if (encryptedTitle !== undefined) {
      updateSet.encrypted_title = encryptedTitle ? String(encryptedTitle) : null;
      if (encryptedTitle) updateSet.title = '';
    }
    if (title !== undefined && !updateSet.encrypted_title) updateSet.title = String(title).trim();
    if (coverEntryId !== undefined) updateSet.cover_entry_id = coverEntryId ? String(coverEntryId) : null;
    if (sortOrder !== undefined) updateSet.sort_order = String(sortOrder);
    if (isExcludedFromMemories !== undefined) updateSet.is_excluded_from_memories = Boolean(isExcludedFromMemories);

    const colsCol = await col('collections');
    const result = await colsCol.updateOne({ id, user_id: userId }, { $set: updateSet });
    if (result.matchedCount === 0) return res.status(404).json({ error: 'Album not found' });
    if (isExcludedFromMemories !== undefined) await invalidateUserPhotoCaches(userId);
    return res.json({ ok: true, id });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to update album' });
  }
});

router.delete('/collections/:id', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const id = String(req.params.id || '').trim();
    const colsCol = await col('collections');
    const deleted = await colsCol.deleteOne({ id, user_id: userId });
    if (deleted.deletedCount === 0) return res.status(404).json({ error: 'Album not found' });

    // Remove ONLY album membership rows, NEVER delete underlying photos
    const itemsCol = await col('collection_items');
    await itemsCol.deleteMany({ collection_id: id, user_id: userId });
    await invalidateUserPhotoCaches(userId);
    return res.json({ ok: true, id });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to delete album' });
  }
});

router.get('/collections/:id/items', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const id = String(req.params.id || '').trim();
    const colsCol = await col('collections');
    const album = await colsCol.findOne({ id, user_id: userId });
    if (!album) return res.status(404).json({ error: 'Album not found' });

    const itemsCol = await col('collection_items');
    const links = await itemsCol.find({ collection_id: id, user_id: userId }).toArray();
    const entryIds = Array.from(new Set(links.map((l) => String(l.entry_id))));
    if (entryIds.length === 0) {
      return res.json({ album, items: [], hasMore: false, nextCursor: null, total: 0 });
    }

    const cacheCol = await col('file_metadata_cache');
    const deviceOnlineMap = await getUserDeviceOnlineMap(userId);
    const ownerFilter = buildUserCacheOwnerFilter(userId, Array.from(deviceOnlineMap.keys()));
    const docs = deduplicateAssetRows(
      await cacheCol
        .find({ ...ownerFilter, entry_id: { $in: entryIds }, is_deleted: { $ne: true } })
        .toArray()
    ).map(normalizeAssetForTimeline);

    const sortKey = String(req.query.sort || album.sort_order || 'taken_desc');
    docs.sort((a, b) => {
      if (sortKey === 'taken_asc') return new Date(a.taken_at).getTime() - new Date(b.taken_at).getTime();
      if (sortKey === 'added_desc') return new Date(b.uploaded_at).getTime() - new Date(a.uploaded_at).getTime();
      return new Date(b.taken_at).getTime() - new Date(a.taken_at).getTime();
    });

    const limitNum = Math.min(200, Math.max(1, Number(req.query.limit) || 100));
    const parsedCursor = decodeCursor(req.query.cursor);
    const offset = Math.max(0, Number(parsedCursor?.offset) || 0);
    const slice = docs.slice(offset, offset + limitNum);
    const hasMore = offset + slice.length < docs.length;

    return res.json({
      album: {
        id: album.id,
        title: album.title || '',
        encryptedTitle: album.encrypted_title || null,
        sortOrder: album.sort_order || 'taken_desc',
        isExcludedFromMemories: Boolean(album.is_excluded_from_memories),
        coverEntryId: album.cover_entry_id || null,
        mediaCount: docs.length,
      },
      items: slice.map((d) => mapDocWithDeviceMap(d, deviceOnlineMap)),
      total: docs.length,
      hasMore,
      nextCursor: hasMore ? encodeCursor({ offset: offset + slice.length }) : null,
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to load album contents' });
  }
});

router.post('/collections/:id/items', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const id = String(req.params.id || '').trim();
    const { items = [] } = req.body || {};
    if (!Array.isArray(items) || items.length === 0) {
      return res.status(400).json({ error: 'items array is required' });
    }
    const colsCol = await col('collections');
    const album = await colsCol.findOne({ id, user_id: userId });
    if (!album) return res.status(404).json({ error: 'Album not found' });

    const now = new Date();
    const itemsCol = await col('collection_items');
    const ops = [];
    let firstEntryId = null;

    for (const item of items.slice(0, 500)) {
      const entryId = String(typeof item === 'string' ? item : item?.entryId || '').trim();
      const deviceId = String((typeof item === 'object' ? item?.deviceId : '') || '').trim();
      const volumeKey = String((typeof item === 'object' ? item?.volumeKey : 'internal') || 'internal').trim();
      if (!entryId) continue;
      if (!firstEntryId) firstEntryId = entryId;
      const linkId = `${id}:${entryId}`;
      ops.push({
        updateOne: {
          filter: { id: linkId },
          update: {
            $set: {
              id: linkId,
              collection_id: id,
              user_id: userId,
              entry_id: entryId,
              device_id: deviceId || undefined,
              volume_key: volumeKey,
              added_at: now,
            },
          },
          upsert: true,
        },
      });
    }

    if (ops.length > 0) {
      await itemsCol.bulkWrite(ops, { ordered: false });
      const colSet = { updated_at: now };
      if (!album.cover_entry_id && firstEntryId) colSet.cover_entry_id = firstEntryId;
      await colsCol.updateOne({ id, user_id: userId }, { $set: colSet });
      await invalidateUserPhotoCaches(userId);
    }
    return res.status(201).json({ ok: true, added: ops.length });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to add items to album' });
  }
});

router.delete('/collections/:id/items', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const id = String(req.params.id || '').trim();
    const { entryIds = [] } = req.body || {};
    if (!Array.isArray(entryIds) || entryIds.length === 0) {
      return res.status(400).json({ error: 'entryIds array is required' });
    }
    const cleanIds = entryIds.slice(0, 500).map((e) => String(e).trim()).filter(Boolean);
    const itemsCol = await col('collection_items');
    await itemsCol.deleteMany({ collection_id: id, user_id: userId, entry_id: { $in: cleanIds } });
    const colsCol = await col('collections');
    await colsCol.updateOne({ id, user_id: userId }, { $set: { updated_at: new Date() } });
    await invalidateUserPhotoCaches(userId);
    return res.json({ ok: true, removed: cleanIds.length });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to remove items from album' });
  }
});

// =========================================================================
// Deterministic Memories Engine & Controls (/api/photos/memories)
// =========================================================================

router.get('/memories', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const monthDay = req.query.monthDay ? String(req.query.monthDay) : null;
    const data = await buildMemoriesForUser(userId, { monthDayOverride: monthDay });
    const deviceOnlineMap = await getUserDeviceOnlineMap(userId);

    const mapGroup = (arr = [], prop) =>
      arr.map((g) => ({
        ...g,
        coverItem: g.coverItem ? mapDocWithDeviceMap(g.coverItem, deviceOnlineMap) : null,
        [prop]: Array.isArray(g[prop]) ? g[prop].map((d) => mapDocWithDeviceMap(d, deviceOnlineMap)) : [],
      }));

    return res.json({
      ...data,
      onThisDay: mapGroup(data.onThisDay, 'items'),
      monthly: mapGroup(data.monthly, 'sampleItems'),
      recentHighlights: (data.recentHighlights || []).map((d) => mapDocWithDeviceMap(d, deviceOnlineMap)),
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to build memories' });
  }
});

router.post('/memories/refresh', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    await invalidateUserPhotoCaches(userId);
    const data = await buildMemoriesForUser(userId, {
      monthDayOverride: req.body?.monthDay ? String(req.body.monthDay) : null,
      forceRefresh: true,
    });
    const deviceOnlineMap = await getUserDeviceOnlineMap(userId);
    const mapGroup = (arr = [], prop) =>
      arr.map((g) => ({
        ...g,
        coverItem: g.coverItem ? mapDocWithDeviceMap(g.coverItem, deviceOnlineMap) : null,
        [prop]: Array.isArray(g[prop]) ? g[prop].map((d) => mapDocWithDeviceMap(d, deviceOnlineMap)) : [],
      }));
    return res.json({
      ok: true,
      ...data,
      onThisDay: mapGroup(data.onThisDay, 'items'),
      monthly: mapGroup(data.monthly, 'sampleItems'),
      recentHighlights: (data.recentHighlights || []).map((d) => mapDocWithDeviceMap(d, deviceOnlineMap)),
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to refresh memories' });
  }
});

router.patch('/memories/prefs', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const {
      disabled,
      hideMemoryId,
      unhideMemoryId,
      favoriteMemoryId,
      unfavoriteMemoryId,
      excludedDates,
      excludedCollectionIds,
    } = req.body || {};

    const prefsCol = await col('memory_prefs');
    const existing = (await prefsCol.findOne({ user_id: userId })) || { user_id: userId };

    const hiddenSet = new Set(Array.isArray(existing.hidden_memory_ids) ? existing.hidden_memory_ids : []);
    if (hideMemoryId) hiddenSet.add(String(hideMemoryId));
    if (unhideMemoryId) hiddenSet.delete(String(unhideMemoryId));

    const favSet = new Set(Array.isArray(existing.favorite_memory_ids) ? existing.favorite_memory_ids : []);
    if (favoriteMemoryId) favSet.add(String(favoriteMemoryId));
    if (unfavoriteMemoryId) favSet.delete(String(unfavoriteMemoryId));

    const updateSet = {
      user_id: userId,
      disabled: disabled !== undefined ? Boolean(disabled) : Boolean(existing.disabled),
      hidden_memory_ids: Array.from(hiddenSet),
      favorite_memory_ids: Array.from(favSet),
      excluded_dates: Array.isArray(excludedDates)
        ? excludedDates.map(String)
        : existing.excluded_dates || [],
      excluded_collection_ids: Array.isArray(excludedCollectionIds)
        ? excludedCollectionIds.map(String)
        : existing.excluded_collection_ids || [],
      updated_at: new Date(),
    };

    await prefsCol.updateOne({ user_id: userId }, { $set: updateSet }, { upsert: true });
    await invalidateUserPhotoCaches(userId);
    if (favoriteMemoryId) {
      recordActivityEvent({ userId, category: 'memory', action: 'memory_favorited', status: 'ok' }).catch(() => {});
      recordPreferenceSignal(userId, { group: 'memories', key: String(favoriteMemoryId), delta: 0.25 }).catch(() => {});
    }
    if (hideMemoryId) {
      recordActivityEvent({ userId, category: 'memory', action: 'memory_hidden', status: 'ok' }).catch(() => {});
      recordPreferenceSignal(userId, { group: 'memories', key: String(hideMemoryId), delta: -0.25 }).catch(() => {});
    }
    return res.json({
      ok: true,
      prefs: {
        disabled: updateSet.disabled,
        hiddenMemoryIds: updateSet.hidden_memory_ids,
        favoriteMemoryIds: updateSet.favorite_memory_ids,
        excludedDates: updateSet.excluded_dates,
        excludedCollectionIds: updateSet.excluded_collection_ids,
      },
    });
  } catch (err) {
    return res.status(500).json({ error: err.message || 'Failed to update memory controls' });
  }
});

// =========================================================================
// Yearly Highlights (/api/photos/highlights/:year)
// =========================================================================

router.get('/highlights/:year', requireAuth, async (req, res) => {
  try {
    const userId = req.session.userId;
    const summary = await buildYearlyHighlightsForUser(userId, req.params.year, {
      forceRefresh: req.query.refresh === 'true',
    });
    const deviceOnlineMap = await getUserDeviceOnlineMap(userId);
    return res.json({
      ...summary,
      monthlyDistribution: summary.monthlyDistribution.map((b) => ({
        ...b,
        sampleItems: (b.sampleItems || []).map((d) => mapDocWithDeviceMap(d, deviceOnlineMap)),
      })),
      favoriteItems: (summary.favoriteItems || []).map((d) => mapDocWithDeviceMap(d, deviceOnlineMap)),
      highlightItems: (summary.highlightItems || []).map((d) => mapDocWithDeviceMap(d, deviceOnlineMap)),
    });
  } catch (err) {
    return res.status(err.status || 500).json({ error: err.message || 'Failed to build yearly highlights' });
  }
});

export default router;
