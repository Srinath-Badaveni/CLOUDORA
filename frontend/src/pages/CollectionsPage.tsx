import React, { useCallback, useEffect, useState } from 'react';
import {
  Archive,
  CheckSquare,
  ChevronLeft,
  Clock,
  Edit3,
  FileText,
  Film,
  FolderHeart,
  Heart,
  Image as ImageIcon,
  Layers,
  Plus,
  RotateCcw,
  Share2,
  Smartphone,
  Trash2,
  X,
} from 'lucide-react';
import { apiFetch } from '../api/client';
import { Button } from '../components/Button';
import { Card, StatusPill } from '../components/Card';
import { EmptyState } from '../components/EmptyState';
import { PhotoTile } from '../components/PhotoTile';
import { Skeleton } from '../components/Skeleton';
import { decryptMetadata, encryptMetadata } from '../crypto/e2ee';
import { useVault } from '../crypto/vaultContext';
import { AlbumCollection, FileEntry, SmartCollectionsSummary } from '../types';

type SmartKey = 'favorites' | 'recent' | 'videos' | 'screenshots' | 'documents' | 'archived' | 'trash';

interface CollectionsPageProps {
  onOpenViewer: (entry: FileEntry, allItems: FileEntry[]) => void;
  onAddToAlbum?: (entryIds: string[]) => void;
  onShareEntry?: (entry: FileEntry) => void;
  refreshNonce?: number;
}

export const CollectionsPage: React.FC<CollectionsPageProps> = ({
  onOpenViewer,
  onAddToAlbum,
  onShareEntry,
  refreshNonce = 0,
}) => {
  const { vrk } = useVault();
  const [smart, setSmart] = useState<SmartCollectionsSummary>({
    allPhotos: 0,
    favorites: 0,
    recentlyAdded: 0,
    videos: 0,
    screenshots: 0,
    documents: 0,
    archived: 0,
    trash: 0,
  });
  const [albums, setAlbums] = useState<AlbumCollection[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const [activeSmart, setActiveSmart] = useState<SmartKey | null>(null);
  const [activeAlbum, setActiveAlbum] = useState<AlbumCollection | null>(null);
  const [viewItems, setViewItems] = useState<FileEntry[]>([]);
  const [viewLoading, setViewLoading] = useState(false);
  const [albumSort, setAlbumSort] = useState('taken_desc');
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set());

  const [newAlbumTitle, setNewAlbumTitle] = useState('');
  const [creatingAlbum, setCreatingAlbum] = useState(false);
  const [renameAlbumTitle, setRenameAlbumTitle] = useState('');
  const [renaming, setRenaming] = useState(false);
  const [trashBusy, setTrashBusy] = useState(false);

  const allViewIds = viewItems.map((it) => it.entryId || '').filter(Boolean);
  const allViewSelected = allViewIds.length > 0 && allViewIds.every((id) => selectedIds.has(id));
  const toggleSelectAllView = () => {
    setSelectedIds(allViewSelected ? new Set() : new Set(allViewIds));
  };

  const handleEmptyTrash = async (entryIds?: string[]) => {
    const isSubset = Array.isArray(entryIds) && entryIds.length > 0;
    const count = isSubset ? entryIds.length : viewItems.length;
    if (count <= 0 || trashBusy) return;
    const msg = isSubset
      ? `Permanently delete ${count} selected item(s) from Trash, your phone, and cloud backups? This cannot be undone.`
      : `Clear all ${count} item(s) in Trash permanently from your phone and cloud backups? This cannot be undone.`;
    if (!window.confirm(msg)) return;
    setTrashBusy(true);
    try {
      if (isSubset && entryIds.length > 2000) {
        for (let i = 0; i < entryIds.length; i += 2000) {
          await apiFetch('/api/photos/trash/empty', {
            method: 'POST',
            body: JSON.stringify({ entryIds: entryIds.slice(i, i + 2000) }),
          });
        }
      } else {
        await apiFetch('/api/photos/trash/empty', {
          method: 'POST',
          body: JSON.stringify(isSubset ? { entryIds } : {}),
        });
      }
      if (isSubset) {
        const dropSet = new Set(entryIds);
        setViewItems((cur) => cur.filter((it) => !it.entryId || !dropSet.has(it.entryId)));
        setSelectedIds(new Set());
        setSmart((s) => ({ ...s, trash: Math.max(0, s.trash - entryIds.length) }));
      } else {
        setViewItems([]);
        setSelectedIds(new Set());
        setSmart((s) => ({ ...s, trash: 0 }));
      }
    } finally {
      setTrashBusy(false);
    }
  };

  const decryptEntries = useCallback(
    async (list: FileEntry[]): Promise<FileEntry[]> => {
      if (!vrk) return list;
      return Promise.all(
        list.map(async (raw) => {
          if (raw.encryptedMeta && raw.entryId) {
            try {
              const meta = await decryptMetadata(vrk, raw.encryptedMeta, raw.entryId);
              return {
                ...raw,
                name: meta.name || raw.name,
                relativePath: meta.relativePath || raw.relativePath,
                mimeCategory: meta.mimeCategory || raw.mimeCategory,
                size: meta.size || raw.size,
                takenAt: raw.takenAt || meta.takenAt || meta.modifiedAt || raw.modifiedAt,
                modifiedAt: meta.modifiedAt || raw.modifiedAt,
                width: raw.width || meta.width,
                height: raw.height || meta.height,
                durationMs: raw.durationMs ?? meta.durationMs,
                cameraMake: meta.cameraMake,
                cameraModel: meta.cameraModel,
                gpsLat: meta.gpsLat,
                gpsLon: meta.gpsLon,
                locationLabel: meta.locationLabel,
                blurDataUrl: meta.blurDataUrl,
                isScreenshot: raw.isScreenshot ?? meta.isScreenshot,
              };
            } catch {
              return raw;
            }
          }
          return raw;
        })
      );
    },
    [vrk]
  );

  const resolveAlbumTitle = useCallback(
    async (album: AlbumCollection): Promise<AlbumCollection> => {
      let resolvedTitle = album.title;
      if (vrk && album.encryptedTitle) {
        try {
          const m = await decryptMetadata(vrk, album.encryptedTitle, `album:${album.id}`);
          if (m.name) resolvedTitle = m.name;
        } catch {
          // keep fallback
        }
      }
      const coverArr = album.coverItem ? await decryptEntries([album.coverItem]) : [];
      return {
        ...album,
        title: resolvedTitle || 'Untitled Album',
        coverItem: coverArr[0] || null,
      };
    },
    [vrk, decryptEntries]
  );

  const loadOverview = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const resp = await apiFetch<{ smart: SmartCollectionsSummary; albums: AlbumCollection[] }>(
        '/api/photos/collections'
      );
      setSmart(resp.smart);
      const resolved = await Promise.all((resp.albums || []).map(resolveAlbumTitle));
      setAlbums(resolved);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to load collections');
    } finally {
      setLoading(false);
    }
  }, [resolveAlbumTitle]);

  useEffect(() => {
    loadOverview();
  }, [loadOverview, refreshNonce]);

  const openSmartCollection = useCallback(
    async (key: SmartKey) => {
      setActiveSmart(key);
      setActiveAlbum(null);
      setSelectedIds(new Set());
      setViewLoading(true);
      try {
        const qs = new URLSearchParams({ limit: '150' });
        if (key === 'favorites') {
          qs.set('favorite', 'true');
          qs.set('kind', 'all');
        } else if (key === 'recent') {
          qs.set('sort', 'added_desc');
          qs.set('kind', 'media');
        } else if (key === 'videos') {
          qs.set('kind', 'video');
        } else if (key === 'screenshots') {
          qs.set('screenshot', 'true');
        } else if (key === 'documents') {
          qs.set('kind', 'document');
        } else if (key === 'archived') {
          qs.set('archived', 'only');
          qs.set('kind', 'all');
        } else if (key === 'trash') {
          qs.set('deleted', 'only');
          qs.set('archived', 'include');
          qs.set('kind', 'all');
        }
        const resp = await apiFetch<{ items: FileEntry[] }>(`/api/photos/timeline?${qs.toString()}`);
        setViewItems(await decryptEntries(resp.items || []));
      } finally {
        setViewLoading(false);
      }
    },
    [decryptEntries]
  );

  const openAlbum = useCallback(
    async (album: AlbumCollection, sortOverride?: string) => {
      setActiveAlbum(album);
      setActiveSmart(null);
      setSelectedIds(new Set());
      const effSort = sortOverride || album.sortOrder || 'taken_desc';
      setAlbumSort(effSort);
      setRenameAlbumTitle(album.title);
      setViewLoading(true);
      try {
        const resp = await apiFetch<{ album: AlbumCollection; items: FileEntry[] }>(
          `/api/photos/collections/${encodeURIComponent(album.id)}/items?sort=${encodeURIComponent(effSort)}`
        );
        setViewItems(await decryptEntries(resp.items || []));
      } finally {
        setViewLoading(false);
      }
    },
    [decryptEntries]
  );

  const handleCreateAlbum = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = newAlbumTitle.trim();
    if (!trimmed) return;
    setCreatingAlbum(true);
    try {
      const resp = await apiFetch<{ album: AlbumCollection }>('/api/photos/collections', {
        method: 'POST',
        body: JSON.stringify({ title: trimmed }),
      });
      if (vrk && resp.album?.id) {
        const encTitle = await encryptMetadata(
          vrk,
          {
            name: trimmed,
            relativePath: trimmed,
            parentPath: '',
            mimeCategory: 'album',
            size: 0,
            modifiedAt: new Date().toISOString(),
          },
          `album:${resp.album.id}`
        );
        await apiFetch(`/api/photos/collections/${encodeURIComponent(resp.album.id)}`, {
          method: 'PATCH',
          body: JSON.stringify({ encryptedTitle: encTitle }),
        });
      }
      setNewAlbumTitle('');
      await loadOverview();
    } finally {
      setCreatingAlbum(false);
    }
  };

  const handleRenameAlbum = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!activeAlbum || !renameAlbumTitle.trim()) return;
    const trimmed = renameAlbumTitle.trim();
    if (vrk) {
      const encTitle = await encryptMetadata(
        vrk,
        {
          name: trimmed,
          relativePath: trimmed,
          parentPath: '',
          mimeCategory: 'album',
          size: 0,
          modifiedAt: new Date().toISOString(),
        },
        `album:${activeAlbum.id}`
      );
      await apiFetch(`/api/photos/collections/${encodeURIComponent(activeAlbum.id)}`, {
        method: 'PATCH',
        body: JSON.stringify({ encryptedTitle: encTitle }),
      });
    } else {
      await apiFetch(`/api/photos/collections/${encodeURIComponent(activeAlbum.id)}`, {
        method: 'PATCH',
        body: JSON.stringify({ title: trimmed }),
      });
    }
    setActiveAlbum((cur) => (cur ? { ...cur, title: trimmed } : null));
    setRenaming(false);
    void loadOverview();
  };

  const handleDeleteAlbum = async () => {
    if (!activeAlbum) return;
    await apiFetch(`/api/photos/collections/${encodeURIComponent(activeAlbum.id)}`, { method: 'DELETE' });
    setActiveAlbum(null);
    await loadOverview();
  };

  const smartCards: { key: SmartKey; title: string; count: number; icon: React.ReactNode }[] = [
    { key: 'favorites', title: 'Favorites', count: smart.favorites, icon: <Heart size={18} /> },
    { key: 'recent', title: 'Recently Added', count: smart.recentlyAdded, icon: <Clock size={18} /> },
    { key: 'videos', title: 'Videos', count: smart.videos, icon: <Film size={18} /> },
    { key: 'screenshots', title: 'Screenshots', count: smart.screenshots, icon: <Smartphone size={18} /> },
    { key: 'documents', title: 'Documents', count: smart.documents, icon: <FileText size={18} /> },
    { key: 'archived', title: 'Archive', count: smart.archived, icon: <Archive size={18} /> },
    { key: 'trash', title: 'Trash', count: smart.trash, icon: <Trash2 size={18} /> },
  ];

  // Detail View (Smart Collection OR Album)
  if (activeSmart || activeAlbum) {
    const viewTitle = activeAlbum
      ? activeAlbum.title
      : smartCards.find((s) => s.key === activeSmart)?.title || 'Collection';

    return (
      <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
        <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', justifyContent: 'space-between', gap: 10 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Button
              variant="ghost"
              size="sm"
              onClick={() => {
                setActiveSmart(null);
                setActiveAlbum(null);
                void loadOverview();
              }}
            >
              <ChevronLeft size={16} /> Back
            </Button>
            <h2 style={{ margin: 0, fontSize: 'var(--text-lg)' }}>{viewTitle}</h2>
            <StatusPill tone="muted">{viewItems.length}</StatusPill>
          </div>

          {activeSmart === 'trash' && viewItems.length > 0 && (
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
              <Button variant="secondary" size="sm" disabled={trashBusy} onClick={toggleSelectAllView}>
                <CheckSquare size={13} /> {allViewSelected ? 'Deselect All' : 'Select All'}
              </Button>
              <Button variant="danger" size="sm" disabled={trashBusy} onClick={() => void handleEmptyTrash()}>
                <Trash2 size={13} /> Clear All
              </Button>
            </div>
          )}

          {activeAlbum && (
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
              <select
                aria-label="Sort album"
                className="c-select"
                style={{ width: 'auto', minHeight: 34, padding: '4px 10px', fontSize: 'var(--text-xs)' }}
                value={albumSort}
                onChange={async (e) => {
                  const s = e.target.value;
                  setAlbumSort(s);
                  await apiFetch(`/api/photos/collections/${encodeURIComponent(activeAlbum.id)}`, {
                    method: 'PATCH',
                    body: JSON.stringify({ sortOrder: s }),
                  });
                  await openAlbum(activeAlbum, s);
                }}
              >
                <option value="taken_desc">Newest First</option>
                <option value="taken_asc">Oldest First</option>
                <option value="added_desc">Recently Added</option>
              </select>

              <Button
                variant="secondary"
                size="sm"
                onClick={async () => {
                  const next = !activeAlbum.isExcludedFromMemories;
                  await apiFetch(`/api/photos/collections/${encodeURIComponent(activeAlbum.id)}`, {
                    method: 'PATCH',
                    body: JSON.stringify({ isExcludedFromMemories: next }),
                  });
                  setActiveAlbum({ ...activeAlbum, isExcludedFromMemories: next });
                }}
              >
                {activeAlbum.isExcludedFromMemories ? 'Included: Off (Memories)' : 'Include in Memories'}
              </Button>

              <Button variant="secondary" size="sm" onClick={() => setRenaming((r) => !r)}>
                <Edit3 size={13} /> Rename
              </Button>

              {viewItems[0] && onShareEntry && (
                <Button variant="secondary" size="sm" onClick={() => onShareEntry(viewItems[0])}>
                  <Share2 size={13} /> Share Cover
                </Button>
              )}

              <Button variant="danger" size="sm" onClick={handleDeleteAlbum}>
                <Trash2 size={13} /> Delete Album
              </Button>
            </div>
          )}
        </div>

        {renaming && activeAlbum && (
          <Card variant="compact">
            <form onSubmit={handleRenameAlbum} style={{ display: 'flex', gap: 8 }}>
              <input
                className="c-input"
                value={renameAlbumTitle}
                onChange={(e) => setRenameAlbumTitle(e.target.value)}
                placeholder="Album title"
              />
              <Button variant="primary" size="sm" type="submit">
                Save
              </Button>
            </form>
          </Card>
        )}

        {selectedIds.size > 0 && (
          <div className="c-selection-bar">
            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              <Button variant="ghost" size="sm" onClick={() => setSelectedIds(new Set())}>
                <X size={14} />
              </Button>
              <strong>{selectedIds.size} selected</strong>
            </div>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
              {activeAlbum && (
                <>
                  {selectedIds.size === 1 && (
                    <Button
                      variant="secondary"
                      size="sm"
                      onClick={async () => {
                        const coverId = Array.from(selectedIds)[0];
                        await apiFetch(`/api/photos/collections/${encodeURIComponent(activeAlbum.id)}`, {
                          method: 'PATCH',
                          body: JSON.stringify({ coverEntryId: coverId }),
                        });
                        setSelectedIds(new Set());
                      }}
                    >
                      Set as Cover
                    </Button>
                  )}
                  <Button
                    variant="secondary"
                    size="sm"
                    onClick={async () => {
                      const ids = Array.from(selectedIds);
                      await apiFetch(`/api/photos/collections/${encodeURIComponent(activeAlbum.id)}/items`, {
                        method: 'DELETE',
                        body: JSON.stringify({ entryIds: ids }),
                      });
                      setViewItems((cur) => cur.filter((it) => !it.entryId || !selectedIds.has(it.entryId)));
                      setSelectedIds(new Set());
                    }}
                  >
                    Remove from Album
                  </Button>
                </>
              )}
              {activeSmart === 'archived' && (
                <Button
                  variant="secondary"
                  size="sm"
                  onClick={async () => {
                    const ids = Array.from(selectedIds);
                    await apiFetch('/api/photos/batch-flags', {
                      method: 'POST',
                      body: JSON.stringify({ entryIds: ids, isArchived: false }),
                    });
                    setViewItems((cur) => cur.filter((it) => !it.entryId || !selectedIds.has(it.entryId)));
                    setSelectedIds(new Set());
                  }}
                >
                  <RotateCcw size={13} /> Restore from Archive
                </Button>
              )}
              {activeSmart === 'trash' && (
                <>
                  <Button variant="secondary" size="sm" disabled={trashBusy} onClick={toggleSelectAllView}>
                    <CheckSquare size={13} /> {allViewSelected ? 'Deselect All' : 'Select All'}
                  </Button>
                  <Button
                    variant="primary"
                    size="sm"
                    disabled={trashBusy}
                    onClick={async () => {
                      const ids = Array.from(selectedIds);
                      await apiFetch('/api/photos/restore', {
                        method: 'POST',
                        body: JSON.stringify({ entryIds: ids }),
                      });
                      setViewItems((cur) => cur.filter((it) => !it.entryId || !selectedIds.has(it.entryId)));
                      setSelectedIds(new Set());
                      setSmart((s) => ({ ...s, trash: Math.max(0, s.trash - ids.length) }));
                    }}
                  >
                    <RotateCcw size={13} /> Restore
                  </Button>
                  <Button
                    variant="danger"
                    size="sm"
                    disabled={trashBusy}
                    onClick={() => void handleEmptyTrash(Array.from(selectedIds))}
                  >
                    <Trash2 size={13} /> Delete Forever
                  </Button>
                </>
              )}
              {onAddToAlbum && (
                <Button variant="secondary" size="sm" onClick={() => onAddToAlbum(Array.from(selectedIds))}>
                  Add to Album
                </Button>
              )}
            </div>
          </div>
        )}

        {viewLoading ? (
          <div className="c-photo-grid">
            {Array.from({ length: 12 }).map((_, i) => (
              <Skeleton key={i} height={150} />
            ))}
          </div>
        ) : viewItems.length === 0 ? (
          <Card>
            <EmptyState
              icon={<Layers size={28} />}
              title={`No items in ${viewTitle}`}
              description={
                activeAlbum
                  ? 'Select photos in Photos timeline and click Add to Album to populate this album without duplicating files.'
                  : 'Items matching this collection will appear here automatically.'
              }
            />
          </Card>
        ) : (
          <div className="c-photo-grid">
            {viewItems.map((entry) => (
              <PhotoTile
                key={`${entry.deviceId || 'd'}:${entry.volumeKey}:${entry.entryId}`}
                entry={entry}
                vrk={vrk}
                selected={Boolean(entry.entryId && selectedIds.has(entry.entryId))}
                selectionMode={selectedIds.size > 0}
                onClick={(item) => onOpenViewer(item, viewItems)}
                onToggleSelect={(item) => {
                  const id = item.entryId;
                  if (!id) return;
                  setSelectedIds((prev) => {
                    const next = new Set(prev);
                    if (next.has(id)) next.delete(id);
                    else next.add(id);
                    return next;
                  });
                }}
              />
            ))}
          </div>
        )}
      </div>
    );
  }

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 20 }}>
      {error && (
        <Card variant="compact">
          <div style={{ color: 'var(--danger)', fontSize: 'var(--text-sm)' }}>{error}</div>
        </Card>
      )}

      {/* Smart Collections Grid */}
      <section>
        <h2 style={{ margin: '0 0 12px', fontSize: 'var(--text-base)', fontWeight: 700 }}>Smart Collections</h2>
        <div className="c-grid-4">
          {smartCards.map((c) => (
            <Card
              key={c.key}
              variant="compact"
              interactive
              onClick={() => openSmartCollection(c.key)}
              style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', cursor: 'pointer' }}
            >
              <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
                <div
                  style={{
                    width: 34,
                    height: 34,
                    borderRadius: 'var(--radius-control)',
                    background: 'var(--surface-2)',
                    border: '1px solid var(--border)',
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'center',
                  }}
                >
                  {c.icon}
                </div>
                <div>
                  <div style={{ fontWeight: 600, fontSize: 'var(--text-sm)' }}>{c.title}</div>
                  <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>{c.count} items</div>
                </div>
              </div>
            </Card>
          ))}
        </div>
      </section>

      {/* User Albums */}
      <section style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
        <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', justifyContent: 'space-between', gap: 10 }}>
          <h2 style={{ margin: 0, fontSize: 'var(--text-base)', fontWeight: 700 }}>Albums</h2>
          <form onSubmit={handleCreateAlbum} style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
            <input
              className="c-input"
              style={{ width: 200, minHeight: 36, padding: '6px 10px' }}
              placeholder="New album name…"
              value={newAlbumTitle}
              onChange={(e) => setNewAlbumTitle(e.target.value)}
            />
            <Button variant="primary" size="sm" type="submit" disabled={creatingAlbum || !newAlbumTitle.trim()}>
              <Plus size={14} /> Create Album
            </Button>
          </form>
        </div>

        {loading ? (
          <div className="c-grid-4">
            <Skeleton height={180} />
            <Skeleton height={180} />
            <Skeleton height={180} />
          </div>
        ) : albums.length === 0 ? (
          <Card>
            <EmptyState
              icon={<FolderHeart size={28} />}
              title="No albums yet"
              description="Create an album above to group photos & videos without creating duplicate copies."
            />
          </Card>
        ) : (
          <div className="c-media-grid">
            {albums.map((a) => (
              <Card
                key={a.id}
                variant="compact"
                interactive
                onClick={() => openAlbum(a)}
                style={{ padding: 0, overflow: 'hidden', cursor: 'pointer' }}
              >
                <div style={{ aspectRatio: '4 / 3', background: 'var(--surface-2)', position: 'relative' }}>
                  {a.coverItem ? (
                    <PhotoTile
                      entry={a.coverItem}
                      vrk={vrk}
                      selected={false}
                      selectionMode={false}
                      showBackupBadge={false}
                      onClick={() => openAlbum(a)}
                      onToggleSelect={() => {}}
                    />
                  ) : (
                    <div style={{ width: '100%', height: '100%', display: 'flex', alignItems: 'center', justifyContent: 'center', color: 'var(--muted)' }}>
                      <ImageIcon size={24} />
                    </div>
                  )}
                </div>
                <div style={{ padding: '10px 12px', display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                  <div style={{ minWidth: 0 }}>
                    <div style={{ fontWeight: 600, fontSize: 'var(--text-sm)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                      {a.title}
                    </div>
                    <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                      {a.mediaCount} item{a.mediaCount === 1 ? '' : 's'}
                    </div>
                  </div>
                </div>
              </Card>
            ))}
          </div>
        )}
      </section>
    </div>
  );
};
