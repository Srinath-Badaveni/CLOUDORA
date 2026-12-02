import React, { useCallback, useEffect, useRef, useState } from 'react';
import {
  Download, Eye, File, Folder, FolderPlus, Grid, List, Move, Pencil,
  RefreshCw, Search, Share2, Trash2, Upload, AlertTriangle,
} from 'lucide-react';
import { apiFetch, formatBytes, formatTime } from '../api/client';
import { Device, FileEntry } from '../types';

interface Props {
  devices: Device[];
  initialDeviceId?: string;
  initialVolume?: 'internal' | 'microsd';
  categoryFilter?: 'image' | 'video' | 'document' | null;
  title?: string;
}

export const FilesPage: React.FC<Props> = ({
  devices,
  initialDeviceId,
  initialVolume = 'internal',
  categoryFilter = null,
  title = 'My Files',
}) => {
  const activeDevices = devices.filter((d) => d.status !== 'revoked');
  const [deviceId, setDeviceId] = useState(initialDeviceId || activeDevices[0]?.id || '');
  const [volumeKey, setVolumeKey] = useState<'internal' | 'microsd'>(initialVolume);
  const [currentPath, setCurrentPath] = useState('');
  const [entries, setEntries] = useState<FileEntry[]>([]);
  const [stale, setStale] = useState(false);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [search, setSearch] = useState('');
  const [sortBy, setSortBy] = useState<'name' | 'size' | 'modifiedAt' | 'type'>('name');
  const [sortOrder, setSortOrder] = useState<'asc' | 'desc'>('asc');
  const [layout, setLayout] = useState<'list' | 'grid'>('list');
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [uploadStatus, setUploadStatus] = useState<string | null>(null);
  const [isDragging, setIsDragging] = useState(false);
  const [previewEntry, setPreviewEntry] = useState<FileEntry | null>(null);
  const [previewText, setPreviewText] = useState<string>('');
  const fileInputRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (!deviceId && activeDevices[0]?.id) {
      setDeviceId(activeDevices[0].id);
    }
  }, [activeDevices, deviceId]);

  const loadFiles = useCallback(async () => {
    if (!deviceId) return;
    setLoading(true);
    setError('');
    try {
      const qs = new URLSearchParams({
        deviceId,
        volumeKey,
        path: currentPath,
        search,
        sortBy,
        sortOrder,
      });
      const data = await apiFetch<{ entries: FileEntry[]; stale: boolean }>(`/api/files/list?${qs.toString()}`);
      let list = data.entries || [];
      if (categoryFilter) {
        list = list.filter((e) => {
          if (e.isDir) return true;
          if (categoryFilter === 'document') {
            return ['pdf', 'text', 'document'].includes(e.mimeCategory);
          }
          return e.mimeCategory === categoryFilter;
        });
      }
      setEntries(list);
      setStale(Boolean(data.stale));
      setSelected(new Set());
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to load files');
    } finally {
      setLoading(false);
    }
  }, [deviceId, volumeKey, currentPath, search, sortBy, sortOrder, categoryFilter]);

  useEffect(() => {
    loadFiles();
  }, [loadFiles]);

  const selectedDevice = activeDevices.find((d) => d.id === deviceId);
  const isOnline = selectedDevice?.status === 'online';

  const uploadSingleFile = (file: File, index: number, total: number): Promise<void> =>
    new Promise((resolve, reject) => {
      const qs = new URLSearchParams({
        deviceId,
        volumeKey,
        targetDir: currentPath,
        fileName: file.name,
        totalSize: String(file.size),
      });

      const xhr = new XMLHttpRequest();
      xhr.open('POST', `/api/transfers/upload?${qs.toString()}`);
      xhr.withCredentials = true;
      xhr.setRequestHeader('Content-Type', 'application/octet-stream');

      xhr.upload.onprogress = (ev) => {
        if (ev.lengthComputable) {
          const pct = Math.round((ev.loaded / ev.total) * 100);
          setUploadStatus(`Uploading ${index + 1}/${total} (${pct}%)`);
        }
      };
      xhr.onload = () => {
        if (xhr.status >= 200 && xhr.status < 300) {
          resolve();
        } else {
          let msg = 'Upload failed';
          try {
            msg = JSON.parse(xhr.responseText).error || msg;
          } catch {
            // ignore
          }
          reject(new Error(`${file.name}: ${msg}`));
        }
      };
      xhr.onerror = () => reject(new Error(`${file.name}: Network error`));
      xhr.send(file);
    });

  const handleUpload = async (files: FileList | null) => {
    if (!files || files.length === 0 || !deviceId || !isOnline) return;
    setError('');
    const list = Array.from(files);
    try {
      for (let i = 0; i < list.length; i += 1) {
        setUploadStatus(`Uploading ${i + 1}/${list.length} (0%)`);
        await uploadSingleFile(list[i], i, list.length);
      }
      loadFiles();
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Upload failed');
    } finally {
      setUploadStatus(null);
      if (fileInputRef.current) fileInputRef.current.value = '';
    }
  };

  const handleCreateFolder = async () => {
    const name = prompt('New folder name:');
    if (!name) return;
    await apiFetch('/api/files/folder', {
      method: 'POST',
      body: JSON.stringify({ deviceId, volumeKey, parentPath: currentPath, name }),
    });
    loadFiles();
  };

  const handleRename = async (entry: FileEntry) => {
    const newName = prompt('Rename to:', entry.name);
    if (!newName || newName === entry.name) return;
    await apiFetch('/api/files/rename', {
      method: 'POST',
      body: JSON.stringify({ deviceId, volumeKey, path: entry.relativePath, newName }),
    });
    loadFiles();
  };

  const handleMove = async (entry: FileEntry) => {
    const targetDirPath = prompt('Target folder relative path (empty for volume root):', currentPath);
    if (targetDirPath === null) return;
    await apiFetch('/api/files/move', {
      method: 'POST',
      body: JSON.stringify({ deviceId, volumeKey, sourcePath: entry.relativePath, targetDirPath }),
    });
    loadFiles();
  };

  const handleDelete = async (paths: string[]) => {
    if (paths.length === 0) return;
    if (!confirm(`Delete ${paths.length} item(s) permanently from Redmi?`)) return;
    for (const p of paths) {
      await apiFetch('/api/files', {
        method: 'DELETE',
        body: JSON.stringify({ deviceId, volumeKey, path: p }),
      });
    }
    loadFiles();
  };

  const handleShare = async (entry: FileEntry) => {
    const res = await apiFetch<{ token: string }>('/api/files/share', {
      method: 'POST',
      body: JSON.stringify({
        deviceId,
        volumeKey,
        path: entry.relativePath,
        fileName: entry.name,
        expiresInHours: 24,
      }),
    });
    const url = `${window.location.origin}/api/share/${res.token}`;
    if (navigator.share) {
      try {
        await navigator.share({ title: entry.name, url });
        return;
      } catch {
        // user cancelled or unsupported; fallback to clipboard
      }
    }
    await navigator.clipboard.writeText(url);
    alert(`Share link copied to clipboard (valid 24h):\n${url}`);
  };

  const openPreview = async (entry: FileEntry) => {
    setPreviewEntry(entry);
    setPreviewText('');
    if (entry.mimeCategory === 'text') {
      const qs = new URLSearchParams({ deviceId, volumeKey, path: entry.relativePath, preview: '1' });
      const res = await fetch(`/api/transfers/download?${qs.toString()}`, { credentials: 'include' });
      const txt = await res.text();
      setPreviewText(txt.slice(0, 50000));
    }
  };

  const downloadUrl = (entry: FileEntry, preview = false) => {
    const qs = new URLSearchParams({
      deviceId,
      volumeKey,
      path: entry.relativePath,
      ...(preview ? { preview: '1' } : {}),
    });
    return `/api/transfers/download?${qs.toString()}`;
  };

  const breadcrumbs = currentPath ? currentPath.split('/') : [];

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
      <div className="card" style={{ display: 'flex', flexWrap: 'wrap', gap: 10, alignItems: 'center', justifyContent: 'space-between' }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
          <h3 style={{ margin: 0 }}>{title}</h3>
          <select value={volumeKey} onChange={(e) => { setVolumeKey(e.target.value as 'internal' | 'microsd'); setCurrentPath(''); }}>
            <option value="internal">Internal Storage</option>
            <option value="microsd">Portable microSD</option>
          </select>
        </div>

        <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
          <input
            type="file"
            multiple
            ref={fileInputRef}
            style={{ display: 'none' }}
            onChange={(e) => handleUpload(e.target.files)}
          />
          <button className="btn-primary" disabled={!isOnline || uploadStatus !== null} onClick={() => fileInputRef.current?.click()}>
            <Upload size={14} style={{ verticalAlign: 'middle', marginRight: 6 }} />
            {uploadStatus ?? 'Upload'}
          </button>
          <button className="btn-secondary" disabled={!isOnline} onClick={handleCreateFolder}>
            <FolderPlus size={14} style={{ verticalAlign: 'middle', marginRight: 6 }} />
            New Folder
          </button>
          {selected.size > 0 && (
            <button className="btn-danger" disabled={!isOnline} onClick={() => handleDelete(Array.from(selected))}>
              <Trash2 size={14} style={{ verticalAlign: 'middle', marginRight: 6 }} />
              Delete ({selected.size})
            </button>
          )}
          <button className="btn-secondary" onClick={loadFiles}>
            <RefreshCw size={14} />
          </button>
        </div>
      </div>

      {stale && (
        <div className="card" style={{ borderColor: 'rgba(245,158,11,0.5)', background: 'rgba(245,158,11,0.1)', display: 'flex', alignItems: 'center', gap: 10 }}>
          <AlertTriangle size={18} color="#fcd34d" />
          <span style={{ fontSize: '0.88rem', color: '#fcd34d' }}>
            Redmi is offline — showing cached metadata (stale). Uploads, downloads, and file mutations are disabled until the device reconnects.
          </span>
        </div>
      )}

      {error && (
        <div className="card" style={{ borderColor: 'rgba(239,68,68,0.5)', color: '#fca5a5' }}>
          {error}
        </div>
      )}

      <div className="card" style={{ display: 'flex', flexWrap: 'wrap', gap: 10, alignItems: 'center', justifyContent: 'space-between' }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap', fontSize: '0.88rem' }}>
          <button className="btn-secondary" style={{ padding: '4px 10px' }} onClick={() => setCurrentPath('')}>
            {volumeKey === 'internal' ? 'Internal' : 'microSD'}
          </button>
          {breadcrumbs.map((part, idx) => {
            const pathUpTo = breadcrumbs.slice(0, idx + 1).join('/');
            return (
              <React.Fragment key={pathUpTo}>
                <span style={{ color: 'var(--muted)' }}>/</span>
                <button className="btn-secondary" style={{ padding: '4px 10px' }} onClick={() => setCurrentPath(pathUpTo)}>
                  {part}
                </button>
              </React.Fragment>
            );
          })}
        </div>

        <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap' }}>
          <div style={{ position: 'relative' }}>
            <Search size={14} style={{ position: 'absolute', left: 10, top: 11, color: 'var(--muted)' }} />
            <input
              type="text"
              placeholder="Search..."
              value={search}
              onChange={(e) => setSearch(e.target.value)}
              style={{ paddingLeft: 30, width: 170 }}
            />
          </div>
          <select value={sortBy} onChange={(e) => setSortBy(e.target.value as typeof sortBy)}>
            <option value="name">Name</option>
            <option value="size">Size</option>
            <option value="modifiedAt">Modified</option>
            <option value="type">Type</option>
          </select>
          <button className="btn-secondary" onClick={() => setSortOrder((o) => (o === 'asc' ? 'desc' : 'asc'))}>
            {sortOrder.toUpperCase()}
          </button>
          <button className="btn-secondary" onClick={() => setLayout((l) => (l === 'list' ? 'grid' : 'list'))}>
            {layout === 'list' ? <Grid size={14} /> : <List size={14} />}
          </button>
        </div>
      </div>

      <div
        className={`card ${isDragging ? 'drop-active' : ''}`}
        style={{ padding: layout === 'list' ? 0 : 16, overflowX: 'auto' }}
        onDragOver={(e) => {
          e.preventDefault();
          if (isOnline) setIsDragging(true);
        }}
        onDragLeave={() => setIsDragging(false)}
        onDrop={(e) => {
          e.preventDefault();
          setIsDragging(false);
          if (isOnline && e.dataTransfer.files?.length) {
            handleUpload(e.dataTransfer.files);
          }
        }}
      >
        {loading ? (
          <div style={{ padding: 24, color: 'var(--muted)' }}>Loading from Redmi...</div>
        ) : entries.length === 0 ? (
          <div style={{ padding: 24, color: 'var(--muted)' }}>This folder is empty.</div>
        ) : layout === 'list' ? (
          <table className="table">
            <thead>
              <tr>
                <th style={{ width: 32 }}></th>
                <th>Name</th>
                <th>Size</th>
                <th>Modified</th>
                <th style={{ textAlign: 'right' }}>Actions</th>
              </tr>
            </thead>
            <tbody>
              {entries.map((e) => (
                <tr key={e.relativePath}>
                  <td>
                    <input
                      type="checkbox"
                      checked={selected.has(e.relativePath)}
                      onChange={(ev) => {
                        const next = new Set(selected);
                        if (ev.target.checked) next.add(e.relativePath);
                        else next.delete(e.relativePath);
                        setSelected(next);
                      }}
                    />
                  </td>
                  <td>
                    <button
                      style={{ background: 'transparent', color: 'var(--text)', padding: 0, display: 'flex', alignItems: 'center', gap: 8 }}
                      onClick={() => (e.isDir ? setCurrentPath(e.relativePath) : openPreview(e))}
                    >
                      {e.isDir ? <Folder size={16} color="#60a5fa" /> : <File size={16} color="#94a3b8" />}
                      <span>{e.name}</span>
                    </button>
                  </td>
                  <td>{e.isDir ? '—' : formatBytes(e.size)}</td>
                  <td style={{ color: 'var(--muted)' }}>{formatTime(e.modifiedAt)}</td>
                  <td style={{ textAlign: 'right', whiteSpace: 'nowrap' }}>
                    {!e.isDir && isOnline && (
                      <>
                        {['image', 'video', 'pdf', 'text'].includes(e.mimeCategory) && (
                          <button className="btn-secondary" style={{ padding: '4px 8px', marginRight: 4 }} onClick={() => openPreview(e)} title="Preview">
                            <Eye size={13} />
                          </button>
                        )}
                        <a href={downloadUrl(e)} className="btn-secondary" style={{ padding: '5px 8px', marginRight: 4, display: 'inline-block' }} title="Download">
                          <Download size={13} />
                        </a>
                        <button className="btn-secondary" style={{ padding: '4px 8px', marginRight: 4 }} onClick={() => handleShare(e)} title="Share">
                          <Share2 size={13} />
                        </button>
                      </>
                    )}
                    <button className="btn-secondary" disabled={!isOnline} style={{ padding: '4px 8px', marginRight: 4 }} onClick={() => handleRename(e)} title="Rename">
                      <Pencil size={13} />
                    </button>
                    <button className="btn-secondary" disabled={!isOnline} style={{ padding: '4px 8px', marginRight: 4 }} onClick={() => handleMove(e)} title="Move">
                      <Move size={13} />
                    </button>
                    <button className="btn-danger" disabled={!isOnline} style={{ padding: '4px 8px' }} onClick={() => handleDelete([e.relativePath])} title="Delete">
                      <Trash2 size={13} />
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        ) : (
          <div className="grid-3">
            {entries.map((e) => (
              <div
                key={e.relativePath}
                style={{
                  background: 'var(--bg)',
                  border: '1px solid var(--border)',
                  borderRadius: 10,
                  padding: 14,
                  display: 'flex',
                  flexDirection: 'column',
                  gap: 8,
                }}
              >
                <div style={{ display: 'flex', alignItems: 'center', gap: 8, cursor: 'pointer' }} onClick={() => (e.isDir ? setCurrentPath(e.relativePath) : openPreview(e))}>
                  {e.isDir ? <Folder size={20} color="#60a5fa" /> : <File size={20} color="#94a3b8" />}
                  <strong style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{e.name}</strong>
                </div>
                <div style={{ fontSize: '0.78rem', color: 'var(--muted)' }}>
                  {e.isDir ? 'Folder' : formatBytes(e.size)} • {e.mimeCategory}
                </div>
              </div>
            ))}
          </div>
        )}
      </div>

      {previewEntry && (
        <div className="modal-backdrop" onClick={() => setPreviewEntry(null)}>
          <div className="modal" onClick={(e) => e.stopPropagation()} style={{ maxWidth: 820 }}>
            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 14 }}>
              <h4 style={{ margin: 0 }}>{previewEntry.name}</h4>
              <button className="btn-secondary" onClick={() => setPreviewEntry(null)}>Close</button>
            </div>

            {previewEntry.mimeCategory === 'image' && (
              <img src={downloadUrl(previewEntry, true)} alt={previewEntry.name} style={{ maxWidth: '100%', maxHeight: '70vh', borderRadius: 8 }} />
            )}
            {previewEntry.mimeCategory === 'video' && (
              <video src={downloadUrl(previewEntry, true)} controls style={{ width: '100%', maxHeight: '70vh', borderRadius: 8 }} />
            )}
            {previewEntry.mimeCategory === 'pdf' && (
              <iframe src={downloadUrl(previewEntry, true)} title={previewEntry.name} style={{ width: '100%', height: '70vh', border: 'none', borderRadius: 8 }} />
            )}
            {previewEntry.mimeCategory === 'text' && (
              <pre style={{ background: 'var(--bg)', padding: 14, borderRadius: 8, overflow: 'auto', maxHeight: '65vh', fontSize: '0.82rem' }}>
                {previewText || 'Loading text...'}
              </pre>
            )}
            {!['image', 'video', 'pdf', 'text'].includes(previewEntry.mimeCategory) && (
              <p style={{ color: 'var(--muted)' }}>
                Preview not available for this file type. Use Download instead.
              </p>
            )}
          </div>
        </div>
      )}
      {isOnline && (
        <button
          className="fab"
          aria-label="Upload files"
          disabled={uploadStatus !== null}
          onClick={() => fileInputRef.current?.click()}
        >
          <Upload size={22} />
        </button>
      )}
    </div>
  );
};
