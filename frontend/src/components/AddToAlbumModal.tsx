import React, { useEffect, useState } from 'react';
import { FolderPlus, Plus, X } from 'lucide-react';
import { apiFetch } from '../api/client';
import { Button } from './Button';
import { decryptMetadata, encryptMetadata } from '../crypto/e2ee';
import { useVault } from '../crypto/vaultContext';
import { AlbumCollection } from '../types';

interface AddToAlbumModalProps {
  entryIds: string[];
  onClose: () => void;
  onAdded: (albumTitle: string) => void;
}

export const AddToAlbumModal: React.FC<AddToAlbumModalProps> = ({ entryIds, onClose, onAdded }) => {
  const { vrk } = useVault();
  const [albums, setAlbums] = useState<AlbumCollection[]>([]);
  const [loading, setLoading] = useState(true);
  const [newTitle, setNewTitle] = useState('');
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    let cancelled = false;
    (async () => {
      setLoading(true);
      try {
        const resp = await apiFetch<{ albums: AlbumCollection[] }>('/api/photos/collections');
        const resolved = await Promise.all(
          (resp.albums || []).map(async (a) => {
            if (vrk && a.encryptedTitle) {
              try {
                const m = await decryptMetadata(vrk, a.encryptedTitle, `album:${a.id}`);
                if (m.name) return { ...a, title: m.name };
              } catch {
                // fallback
              }
            }
            return { ...a, title: a.title || 'Untitled Album' };
          })
        );
        if (!cancelled) setAlbums(resolved);
      } finally {
        if (!cancelled) setLoading(false);
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [vrk]);

  const addToAlbum = async (albumId: string, albumTitle: string) => {
    setSaving(true);
    try {
      await apiFetch(`/api/photos/collections/${encodeURIComponent(albumId)}/items`, {
        method: 'POST',
        body: JSON.stringify({ items: entryIds.map((entryId) => ({ entryId })) }),
      });
      onAdded(albumTitle);
      onClose();
    } finally {
      setSaving(false);
    }
  };

  const createAndAdd = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = newTitle.trim();
    if (!trimmed) return;
    setSaving(true);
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
      await addToAlbum(resp.album.id, trimmed);
    } finally {
      setSaving(false);
    }
  };

  return (
    <div className="c-backdrop" onClick={onClose}>
      <div className="c-sheet" onClick={(e) => e.stopPropagation()} style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <h3 style={{ margin: 0, fontSize: 'var(--text-base)' }}>Add {entryIds.length} item(s) to album</h3>
          <Button variant="ghost" size="sm" onClick={onClose}>
            <X size={16} />
          </Button>
        </div>

        <form onSubmit={createAndAdd} style={{ display: 'flex', gap: 8 }}>
          <input
            className="c-input"
            placeholder="Create new album…"
            value={newTitle}
            onChange={(e) => setNewTitle(e.target.value)}
          />
          <Button variant="primary" size="sm" type="submit" disabled={saving || !newTitle.trim()}>
            <Plus size={14} /> Create
          </Button>
        </form>

        <div style={{ display: 'flex', flexDirection: 'column', gap: 6, maxHeight: 280, overflowY: 'auto' }}>
          {loading ? (
            <span style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>Loading albums…</span>
          ) : albums.length === 0 ? (
            <span style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>No existing albums yet.</span>
          ) : (
            albums.map((a) => (
              <button
                key={a.id}
                type="button"
                disabled={saving}
                onClick={() => addToAlbum(a.id, a.title)}
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  padding: '10px 12px',
                  borderRadius: 'var(--radius-control)',
                  border: '1px solid var(--border)',
                  background: 'var(--surface-2)',
                  color: 'var(--text)',
                  cursor: 'pointer',
                  fontFamily: 'inherit',
                  fontSize: 'var(--text-sm)',
                }}
              >
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 8 }}>
                  <FolderPlus size={16} /> {a.title}
                </span>
                <span style={{ color: 'var(--muted)', fontSize: 'var(--text-xs)' }}>{a.mediaCount}</span>
              </button>
            ))
          )}
        </div>
      </div>
    </div>
  );
};
