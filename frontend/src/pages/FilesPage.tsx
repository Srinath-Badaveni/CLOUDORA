import React, { useCallback, useEffect, useRef, useState } from 'react';
import {
  AlertTriangle, Download, Eye, File, FileText, Folder, FolderPlus, Grid, List,
  Move, Pause, Pencil, Play, RefreshCw, RotateCcw, Search, Share2, Trash2, Upload, X, XCircle,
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

interface UploadJob {
  id: string;
  file: File;
  transferId: string | null;
  offset: number;
  chunkIndex: number;
  chunkSize: number;
  status: 'uploading' | 'paused' | 'failed' | 'completed';
  speedBps: number;
  error?: string;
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
  const [activeCategory, setActiveCategory] = useState<'all' | 'image' | 'video' | 'document'>(
    categoryFilter || 'all'
  );
  const [currentPath, setCurrentPath] = useState('');
  const [entries, setEntries] = useState<FileEntry[]>([]);
  const [stale, setStale] = useState(false);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [search, setSearch] = useState('');
  const [sortBy, setSortBy] = useState<'name' | 'size' | 'modifiedAt' | 'type'>('name');
  const [sortOrder, setSortOrder] = useState<'asc' | 'desc'>('asc');
  const [layout, setLayout] = useState<'list' | 'grid'>(
    categoryFilter === 'image' || categoryFilter === 'video' ? 'grid' : 'list'
  );
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [uploadJobs, setUploadJobs] = useState<UploadJob[]>([]);
  const [autoRetry, setAutoRetry] = useState<boolean>(() => localStorage.getItem('cloudora_auto_retry') !== 'false');
  const [isDragging, setIsDragging] = useState(false);
  const [previewEntry, setPreviewEntry] = useState<FileEntry | null>(null);
  const [previewText, setPreviewText] = useState<string>('');
  const fileInputRef = useRef<HTMLInputElement>(null);
  const folderInputRef = useRef<HTMLInputElement>(null);
  const pausedJobsRef = useRef<Set<string>>(new Set());

  useEffect(() => {
    setActiveCategory(categoryFilter || 'all');
  }, [categoryFilter]);

  useEffect(() => {
    setLayout(activeCategory === 'image' || activeCategory === 'video' ? 'grid' : 'list');
  }, [activeCategory]);

  useEffect(() => {
    if (!deviceId && activeDevices[0]?.id) {
      setDeviceId(activeDevices[0].id);
    }
  }, [activeDevices, deviceId]);

  const loadFiles = useCallback(async (forceRefresh = false) => {
    if (!deviceId) return;
    setLoading(true);
    setError('');
    try {
      const isCategoryFiltered = activeCategory !== 'all';
      const qs = new URLSearchParams({
        deviceId,
        volumeKey,
        path: isCategoryFiltered ? '' : currentPath,
        search,
        sortBy,
        sortOrder,
        recursive: isCategoryFiltered ? 'true' : 'false',
        category: activeCategory,
        pageSize: '200',
        ...(forceRefresh ? { forceRefresh: 'true' } : {}),
      });
      const data = await apiFetch<{
        entries: FileEntry[];
        stale: boolean;
        volumeUnavailable?: boolean;
        volumeError?: string;
      }>(`/api/files/list?${qs.toString()}`);
      if (data.volumeUnavailable && data.volumeError) {
        setError(data.volumeError);
      }
      let list = data.entries || [];
      if (isCategoryFiltered) {
        list = list.filter((e) => {
          if (e.isDir) return false;
          if (activeCategory === 'document') {
            return ['pdf', 'text', 'document'].includes(e.mimeCategory);
          }
          return e.mimeCategory === activeCategory;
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
  }, [deviceId, volumeKey, currentPath, search, sortBy, sortOrder, activeCategory]);

  useEffect(() => {
    loadFiles();
  }, [loadFiles]);

  const selectedDevice = activeDevices.find((d) => d.id === deviceId);
  const isOnline = selectedDevice?.status === 'online';

  const updateJob = (jobId: string, patch: Partial<UploadJob>) => {
    setUploadJobs((prev) => prev.map((j) => (j.id === jobId ? { ...j, ...patch } : j)));
  };

  const runChunkedUpload = async (job: UploadJob) => {
    pausedJobsRef.current.delete(job.id);
    updateJob(job.id, { status: 'uploading', error: undefined });

    let transferId = job.transferId;
    let offset = job.offset;
    let chunkIndex = job.chunkIndex;
    let chunkSize = job.chunkSize;

    try {
      if (!transferId) {
        const initRes = await apiFetch<{ transferId: string; offset: number; chunkSize: number }>(
          '/api/transfers/upload/init',
          {
            method: 'POST',
            body: JSON.stringify({
              deviceId,
              volumeKey,
              targetDir: currentPath,
              fileName: job.file.name,
              totalSize: job.file.size,
            }),
          }
        );
        transferId = initRes.transferId;
        offset = initRes.offset || 0;
        chunkSize = initRes.chunkSize || 4 * 1024 * 1024;
        updateJob(job.id, { transferId, offset, chunkSize });
      }

      while (offset < job.file.size || (job.file.size === 0 && chunkIndex === 0)) {
        if (pausedJobsRef.current.has(job.id)) {
          updateJob(job.id, { status: 'paused', offset, chunkIndex, transferId });
          return;
        }

        const end = Math.min(job.file.size, offset + chunkSize);
        const slice = job.file.slice(offset, end);
        const t0 = performance.now();

        let attempts = 0;
        const maxAttempts = autoRetry ? 3 : 1;
        let chunkOk = false;
        let lastErr: Error | null = null;

        while (attempts < maxAttempts && !chunkOk) {
          attempts += 1;
          try {
            const qs = new URLSearchParams({
              transferId,
              offset: String(offset),
              chunkIndex: String(chunkIndex),
            });
            const resp = await fetch(`/api/transfers/upload/chunk?${qs.toString()}`, {
              method: 'POST',
              credentials: 'include',
              headers: { 'Content-Type': 'application/octet-stream' },
              body: slice,
            });
            if (!resp.ok) {
              const d = await resp.json().catch(() => ({}));
              throw new Error(d.error || `Chunk failed (${resp.status})`);
            }
            chunkOk = true;
          } catch (err) {
            lastErr = err instanceof Error ? err : new Error('Chunk upload error');
            if (attempts < maxAttempts) {
              await new Promise((r) => setTimeout(r, 1200 * attempts));
            }
          }
        }

        if (!chunkOk) {
          throw lastErr || new Error('Chunk upload failed');
        }

        const dtSec = Math.max(0.05, (performance.now() - t0) / 1000);
        const speedBps = slice.size / dtSec;
        offset = end;
        chunkIndex += 1;
        updateJob(job.id, { offset, chunkIndex, speedBps, transferId });
        if (job.file.size === 0) break;
      }

      await apiFetch('/api/transfers/upload/finish', {
        method: 'POST',
        body: JSON.stringify({ transferId }),
      });

      updateJob(job.id, { status: 'completed', offset: job.file.size, speedBps: 0 });
      loadFiles();
    } catch (err) {
      updateJob(job.id, {
        status: 'failed',
        offset,
        chunkIndex,
        transferId,
        speedBps: 0,
        error: err instanceof Error ? err.message : 'Upload failed',
      });
    }
  };

  const handleUpload = async (files: FileList | null, skipExisting = false) => {
    if (!files || files.length === 0 || !deviceId || !isOnline) return;
    setError('');
    const existingMap = new Map(entries.filter((e) => !e.isDir).map((e) => [e.name, e.size]));
    const filtered = Array.from(files).filter((f) => {
      if (!skipExisting) return true;
      const existingSize = existingMap.get(f.name);
      return existingSize === undefined || existingSize !== f.size;
    });
    if (filtered.length === 0) {
      setError('All files in that folder are already backed up here.');
      return;
    }
    const newJobs: UploadJob[] = filtered.map((file) => ({
      id: `${Date.now()}-${Math.random().toString(36).slice(2, 8)}`,
      file,
      transferId: null,
      offset: 0,
      chunkIndex: 0,
      chunkSize: 4 * 1024 * 1024,
      status: 'uploading',
      speedBps: 0,
    }));
    setUploadJobs((prev) => [...newJobs, ...prev].slice(0, 20));
    if (fileInputRef.current) fileInputRef.current.value = '';
    if (folderInputRef.current) folderInputRef.current.value = '';

    for (const job of newJobs) {
      await runChunkedUpload(job);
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
    const customPass = prompt('Enter a Share Passcode (leave blank to auto-generate a secure passcode):') ?? '';
    const res = await apiFetch<{ token: string; passcode: string }>('/api/files/share', {
      method: 'POST',
      body: JSON.stringify({
        deviceId,
        volumeKey,
        path: entry.relativePath,
        fileName: entry.name,
        expiresInHours: 24,
        ...(customPass.trim() ? { passcode: customPass.trim() } : {}),
      }),
    });
    const url = `${window.location.origin}/api/share/${res.token}`;
    const shareText = `Cloudora Encrypted Share\nFile: ${entry.name}\nLink: ${url}\nPasscode: ${res.passcode}`;
    if (navigator.share) {
      try {
        await navigator.share({ title: entry.name, text: shareText });
        return;
      } catch {
        // fallback to clipboard
      }
    }
    await navigator.clipboard.writeText(shareText);
    alert(`Encrypted share link + passcode copied to clipboard:\n\n${shareText}`);
  };

  const selectedFiles = entries.filter((e) => selected.has(e.relativePath) && !e.isDir);

  const handleBulkDownload = async () => {
    for (let i = 0; i < selectedFiles.length; i += 1) {
      const f = selectedFiles[i];
      const a = document.createElement('a');
      a.href = downloadUrl(f);
      a.download = f.name;
      document.body.appendChild(a);
      a.click();
      document.body.removeChild(a);
      if (i < selectedFiles.length - 1) {
        await new Promise((r) => setTimeout(r, 400));
      }
    }
  };

  const handleBulkShare = async () => {
    if (selectedFiles.length === 0) return;
    const customPass = prompt('Enter a Passcode for these shared files (leave blank to auto-generate):') ?? '';
    const links: string[] = [];
    for (const f of selectedFiles) {
      const res = await apiFetch<{ token: string; passcode: string }>('/api/files/share', {
        method: 'POST',
        body: JSON.stringify({
          deviceId,
          volumeKey,
          path: f.relativePath,
          fileName: f.name,
          expiresInHours: 24,
          ...(customPass.trim() ? { passcode: customPass.trim() } : {}),
        }),
      });
      links.push(`${f.name}\nLink: ${window.location.origin}/api/share/${res.token}\nPasscode: ${res.passcode}`);
    }
    const text = links.join('\n\n');
    if (navigator.share) {
      try {
        await navigator.share({ title: `${selectedFiles.length} Cloudora encrypted files`, text });
        return;
      } catch {
        // fallback to clipboard
      }
    }
    await navigator.clipboard.writeText(text);
    alert(`${selectedFiles.length} encrypted share link(s) + passcode(s) copied to clipboard.`);
  };

  const toggleSelectAll = () => {
    if (selected.size === entries.length && entries.length > 0) {
      setSelected(new Set());
    } else {
      setSelected(new Set(entries.map((e) => e.relativePath)));
    }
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
      <div className="card" style={{ display: 'flex', flexDirection: 'column', gap: 10, padding: '12px 14px' }}>
        <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
          <div style={{ position: 'relative', flex: 1, minWidth: 0 }}>
            <Search size={15} style={{ position: 'absolute', left: 11, top: '50%', transform: 'translateY(-50%)', color: 'var(--muted)' }} />
            <input
              type="text"
              placeholder="Search files..."
              value={search}
              onChange={(e) => setSearch(e.target.value)}
              style={{ width: '100%', paddingLeft: 34, paddingRight: search ? 30 : 10, paddingTop: 8, paddingBottom: 8, fontSize: '0.88rem' }}
            />
            {search && (
              <button
                type="button"
                aria-label="Clear search"
                onClick={() => setSearch('')}
                style={{
                  position: 'absolute',
                  right: 4,
                  top: '50%',
                  transform: 'translateY(-50%)',
                  background: 'transparent',
                  color: 'var(--muted)',
                  padding: 4,
                }}
              >
                <X size={14} />
              </button>
            )}
          </div>

          <input
            type="file"
            multiple
            ref={fileInputRef}
            style={{ display: 'none' }}
            onChange={(e) => handleUpload(e.target.files)}
          />
          <input
            type="file"
            multiple
            // @ts-expect-error webkitdirectory is supported in Chromium/Android Chrome
            webkitdirectory=""
            ref={folderInputRef}
            style={{ display: 'none' }}
            onChange={(e) => handleUpload(e.target.files, true)}
          />
          <button className="btn-primary desktop-inline" disabled={!isOnline} onClick={() => fileInputRef.current?.click()} style={{ alignItems: 'center', gap: 6 }}>
            <Upload size={14} />
            <span>Upload</span>
          </button>
          <button className="btn-secondary desktop-inline" disabled={!isOnline} onClick={() => folderInputRef.current?.click()} title="Backup new files from a folder" style={{ alignItems: 'center', gap: 6 }}>
            <span>Backup Folder</span>
          </button>
          <button className="btn-secondary" disabled={!isOnline} onClick={handleCreateFolder} title="New Folder" style={{ padding: '8px 10px' }}>
            <FolderPlus size={15} />
          </button>
          <button
            className="btn-secondary"
            onClick={() => setLayout((l) => (l === 'list' ? 'grid' : 'list'))}
            title={layout === 'list' ? 'Grid View' : 'List View'}
            style={{ padding: '8px 10px' }}
          >
            {layout === 'list' ? <Grid size={15} /> : <List size={15} />}
          </button>
          <button className="btn-secondary" onClick={() => loadFiles(true)} title="Refresh" style={{ padding: '8px 10px' }}>
            <RefreshCw size={15} />
          </button>
        </div>

        <div className="h-scroll-row">
          <div className="pill-group" style={{ flexShrink: 0 }}>
            <button
              className={`pill-btn ${volumeKey === 'internal' ? 'active' : ''}`}
              onClick={() => { setVolumeKey('internal'); setCurrentPath(''); }}
            >
              Internal
            </button>
            <button
              className={`pill-btn ${volumeKey === 'microsd' ? 'active' : ''}`}
              onClick={() => { setVolumeKey('microsd'); setCurrentPath(''); }}
            >
              SD Card
            </button>
          </div>

          <div className="pill-group" style={{ flexShrink: 0 }}>
            {(
              [
                ['all', 'All'],
                ['image', 'Photos'],
                ['video', 'Videos'],
                ['document', 'Docs'],
              ] as const
            ).map(([cat, label]) => (
              <button
                key={cat}
                className={`pill-btn ${activeCategory === cat ? 'active' : ''}`}
                onClick={() => setActiveCategory(cat)}
              >
                {label}
              </button>
            ))}
          </div>

          <select
            value={sortBy}
            onChange={(e) => setSortBy(e.target.value as typeof sortBy)}
            style={{ padding: '6px 8px', fontSize: '0.8rem', flexShrink: 0 }}
          >
            <option value="name">Name</option>
            <option value="size">Size</option>
            <option value="modifiedAt">Modified</option>
            <option value="type">Type</option>
          </select>

          <button
            className="btn-secondary"
            onClick={() => setSortOrder((o) => (o === 'asc' ? 'desc' : 'asc'))}
            style={{ padding: '6px 9px', fontSize: '0.78rem', flexShrink: 0 }}
          >
            {sortOrder === 'asc' ? '↑' : '↓'}
          </button>

          <label className="desktop-inline" style={{ alignItems: 'center', gap: 5, fontSize: '0.78rem', color: 'var(--muted)', cursor: 'pointer', flexShrink: 0 }}>
            <input
              type="checkbox"
              checked={autoRetry}
              onChange={(e) => {
                setAutoRetry(e.target.checked);
                localStorage.setItem('cloudora_auto_retry', String(e.target.checked));
              }}
            />
            Auto-retry
          </label>
        </div>

        {(breadcrumbs.length > 0 || selected.size > 0) && (
          <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', justifyContent: 'space-between', gap: 8, borderTop: '1px solid var(--border)', paddingTop: 8 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 4, flexWrap: 'wrap', fontSize: '0.82rem' }}>
              <button className="btn-secondary" style={{ padding: '3px 8px', fontSize: '0.78rem' }} onClick={() => setCurrentPath('')}>
                {volumeKey === 'internal' ? 'Internal' : 'SD Card'}
              </button>
              {breadcrumbs.map((part, idx) => {
                const pathUpTo = breadcrumbs.slice(0, idx + 1).join('/');
                return (
                  <React.Fragment key={pathUpTo}>
                    <span style={{ color: 'var(--muted)' }}>/</span>
                    <button className="btn-secondary" style={{ padding: '3px 8px', fontSize: '0.78rem' }} onClick={() => setCurrentPath(pathUpTo)}>
                      {part}
                    </button>
                  </React.Fragment>
                );
              })}
            </div>

            {selected.size > 0 && (
              <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
                {selectedFiles.length > 0 && (
                  <>
                    <button className="btn-secondary" style={{ padding: '5px 9px', fontSize: '0.78rem' }} disabled={!isOnline} onClick={handleBulkDownload}>
                      <Download size={13} style={{ verticalAlign: 'middle', marginRight: 4 }} />
                      Download ({selectedFiles.length})
                    </button>
                    <button className="btn-secondary" style={{ padding: '5px 9px', fontSize: '0.78rem' }} disabled={!isOnline} onClick={handleBulkShare}>
                      <Share2 size={13} style={{ verticalAlign: 'middle', marginRight: 4 }} />
                      Share ({selectedFiles.length})
                    </button>
                  </>
                )}
                <button className="btn-danger" style={{ padding: '5px 9px', fontSize: '0.78rem' }} disabled={!isOnline} onClick={() => handleDelete(Array.from(selected))}>
                  <Trash2 size={13} style={{ verticalAlign: 'middle', marginRight: 4 }} />
                  Delete ({selected.size})
                </button>
                <button className="btn-secondary" style={{ padding: '5px 9px', fontSize: '0.78rem' }} onClick={() => setSelected(new Set())}>
                  Clear
                </button>
              </div>
            )}
          </div>
        )}
      </div>

      {uploadJobs.length > 0 && (
        <div className="card" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <strong style={{ fontSize: '0.9rem' }}>Upload Queue & Resume Tracker</strong>
            <button
              className="btn-secondary"
              style={{ padding: '4px 10px', fontSize: '0.75rem' }}
              onClick={() => setUploadJobs((prev) => prev.filter((j) => j.status === 'uploading' || j.status === 'paused'))}
            >
              Clear Finished
            </button>
          </div>
          {uploadJobs.map((job) => {
            const pct = job.file.size > 0 ? Math.min(100, Math.round((job.offset / job.file.size) * 100)) : 100;
            return (
              <div key={job.id} style={{ background: 'var(--surface-2)', padding: 10, borderRadius: 10, border: '1px solid var(--border)' }}>
                <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8, fontSize: '0.84rem' }}>
                  <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap', fontWeight: 500 }}>
                    {job.file.name}
                  </span>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                    <span className={`badge ${job.status === 'completed' ? 'badge-ok' : job.status === 'failed' ? 'badge-danger' : 'badge-warn'}`}>
                      {job.status} {pct}%
                    </span>
                    {job.status === 'uploading' && (
                      <button
                        className="btn-secondary"
                        style={{ padding: '4px 8px' }}
                        title="Pause"
                        onClick={() => pausedJobsRef.current.add(job.id)}
                      >
                        <Pause size={12} />
                      </button>
                    )}
                    {(job.status === 'paused' || job.status === 'failed') && (
                      <button
                        className="btn-primary"
                        style={{ padding: '4px 8px' }}
                        title="Resume"
                        onClick={() => runChunkedUpload(job)}
                      >
                        <RotateCcw size={12} />
                      </button>
                    )}
                    {job.status !== 'completed' && (
                      <button
                        className="btn-danger"
                        style={{ padding: '4px 8px' }}
                        title="Cancel"
                        onClick={async () => {
                          pausedJobsRef.current.add(job.id);
                          if (job.transferId) {
                            await apiFetch(`/api/transfers/${job.transferId}/cancel`, { method: 'POST' }).catch(() => {});
                          }
                          setUploadJobs((prev) => prev.filter((x) => x.id !== job.id));
                        }}
                      >
                        <XCircle size={12} />
                      </button>
                    )}
                  </div>
                </div>
                <div className="progress-track" style={{ margin: '6px 0' }}>
                  <div className="progress-fill" style={{ width: `${pct}%` }} />
                </div>
                <div style={{ fontSize: '0.75rem', color: 'var(--muted)', display: 'flex', justifyContent: 'space-between' }}>
                  <span>{formatBytes(job.offset)} / {formatBytes(job.file.size)}</span>
                  <span>{job.speedBps > 0 ? `${formatBytes(job.speedBps)}/s` : job.error || ''}</span>
                </div>
              </div>
            );
          })}
        </div>
      )}

      {stale && (
        <div className="card" style={{ borderColor: 'rgba(245,158,11,0.5)', background: 'rgba(245,158,11,0.1)', display: 'flex', alignItems: 'center', gap: 10 }}>
          <AlertTriangle size={18} color="#fcd34d" />
          <span style={{ fontSize: '0.88rem', color: '#fcd34d' }}>
            Redmi is offline — showing cached metadata (stale). Uploads, downloads, and file mutations are disabled until the device reconnects.
          </span>
        </div>
      )}

      {error && (
        <div className="card" style={{ borderColor: 'rgba(220,38,38,0.4)', color: 'var(--danger)' }}>
          {error}
        </div>
      )}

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
          <div style={{ padding: 28, color: 'var(--muted)', textAlign: 'center' }}>
            This folder is empty. Drag &amp; drop files here or tap Upload Files.
          </div>
        ) : layout === 'list' ? (
          <table className="table">
            <thead>
              <tr>
                <th style={{ width: 32 }}>
                  <input
                    type="checkbox"
                    checked={entries.length > 0 && selected.size === entries.length}
                    onChange={toggleSelectAll}
                    title="Select all"
                  />
                </th>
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
          <div>
            {entries.length > 0 && (
              <div style={{ marginBottom: 10, display: 'flex', alignItems: 'center', gap: 10 }}>
                <button className="btn-secondary" style={{ padding: '5px 10px', fontSize: '0.78rem' }} onClick={toggleSelectAll}>
                  {selected.size === entries.length ? 'Deselect All' : 'Select All'}
                </button>
              </div>
            )}
            <div className="grid-3">
              {entries.map((e) => {
                const isSel = selected.has(e.relativePath);
                return (
                  <div
                    key={e.relativePath}
                    className="media-card"
                    style={isSel ? { borderColor: 'var(--accent)', boxShadow: '0 0 0 2px rgba(37,99,235,0.2)' } : undefined}
                  >
                    <div
                      className="media-thumb"
                      onClick={() => (e.isDir ? setCurrentPath(e.relativePath) : openPreview(e))}
                    >
                      <input
                        type="checkbox"
                        checked={isSel}
                        onClick={(ev) => ev.stopPropagation()}
                        onChange={(ev) => {
                          const next = new Set(selected);
                          if (ev.target.checked) next.add(e.relativePath);
                          else next.delete(e.relativePath);
                          setSelected(next);
                        }}
                        style={{
                          position: 'absolute',
                          top: 8,
                          left: 8,
                          zIndex: 5,
                          width: 18,
                          height: 18,
                          cursor: 'pointer',
                        }}
                      />
                  {e.isDir ? (
                    <Folder size={44} color="#60a5fa" />
                  ) : e.mimeCategory === 'image' && isOnline ? (
                    <img
                      src={`/api/files/thumbnail?deviceId=${encodeURIComponent(deviceId)}&volumeKey=${encodeURIComponent(e.volumeKey)}&path=${encodeURIComponent(e.relativePath)}`}
                      alt={e.name}
                      loading="lazy"
                      onError={(ev) => {
                        (ev.currentTarget as HTMLImageElement).style.display = 'none';
                      }}
                    />
                  ) : e.mimeCategory === 'video' && isOnline ? (
                    <>
                      <img
                        src={`/api/files/thumbnail?deviceId=${encodeURIComponent(deviceId)}&volumeKey=${encodeURIComponent(e.volumeKey)}&path=${encodeURIComponent(e.relativePath)}`}
                        alt={e.name}
                        loading="lazy"
                        onError={(ev) => {
                          (ev.currentTarget as HTMLImageElement).style.display = 'none';
                        }}
                      />
                      <div style={{ position: 'absolute', background: 'rgba(6,10,19,0.72)', borderRadius: 999, padding: 10 }}>
                        <Play size={22} color="#fff" />
                      </div>
                    </>
                  ) : e.mimeCategory === 'pdf' ? (
                    <FileText size={40} color="#f87171" />
                  ) : (
                    <File size={40} color="#94a3b8" />
                  )}
                </div>

                <div className="media-body">
                  <strong
                    style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap', fontSize: '0.85rem', cursor: 'pointer' }}
                    onClick={() => (e.isDir ? setCurrentPath(e.relativePath) : openPreview(e))}
                  >
                    {e.name}
                  </strong>
                  <div style={{ fontSize: '0.75rem', color: 'var(--muted)' }}>
                    {e.isDir ? 'Folder' : formatBytes(e.size)}
                  </div>
                  {!e.isDir && isOnline && (
                    <div style={{ display: 'flex', gap: 6, marginTop: 4 }}>
                      <button className="btn-secondary" style={{ padding: '4px 8px', flex: 1 }} onClick={() => openPreview(e)} title="Preview">
                        <Eye size={13} />
                      </button>
                      <a href={downloadUrl(e)} className="btn-secondary" style={{ padding: '4px 8px', flex: 1, textAlign: 'center' }} title="Download">
                        <Download size={13} />
                      </a>
                      <button className="btn-secondary" style={{ padding: '4px 8px', flex: 1 }} onClick={() => handleShare(e)} title="Share">
                        <Share2 size={13} />
                      </button>
                      <button className="btn-danger" style={{ padding: '4px 8px' }} onClick={() => handleDelete([e.relativePath])} title="Delete">
                        <Trash2 size={13} />
                      </button>
                    </div>
                  )}
                </div>
              </div>
                );
              })}
            </div>
          </div>
        )}
      </div>

      {previewEntry && (
        <div className="modal-backdrop" onClick={() => setPreviewEntry(null)}>
          <div className="modal" onClick={(e) => e.stopPropagation()} style={{ maxWidth: 860 }}>
            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 10, marginBottom: 14 }}>
              <h4 style={{ margin: 0, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{previewEntry.name}</h4>
              <div style={{ display: 'flex', gap: 8 }}>
                <a href={downloadUrl(previewEntry)} className="btn-primary" style={{ padding: '7px 12px', fontSize: '0.82rem' }}>
                  <Download size={13} style={{ verticalAlign: 'middle', marginRight: 4 }} />
                  Download
                </a>
                <button className="btn-secondary" onClick={() => setPreviewEntry(null)}>Close</button>
              </div>
            </div>

            {previewEntry.mimeCategory === 'image' && (
              <img src={downloadUrl(previewEntry, true)} alt={previewEntry.name} style={{ maxWidth: '100%', maxHeight: '72vh', borderRadius: 10, display: 'block', margin: '0 auto' }} />
            )}
            {previewEntry.mimeCategory === 'video' && (
              <video src={downloadUrl(previewEntry, true)} controls autoPlay style={{ width: '100%', maxHeight: '72vh', borderRadius: 10 }} />
            )}
            {previewEntry.mimeCategory === 'pdf' && (
              <iframe src={downloadUrl(previewEntry, true)} title={previewEntry.name} style={{ width: '100%', height: '72vh', border: 'none', borderRadius: 10 }} />
            )}
            {previewEntry.mimeCategory === 'text' && (
              <pre style={{ background: 'var(--bg)', padding: 14, borderRadius: 10, overflow: 'auto', maxHeight: '65vh', fontSize: '0.82rem' }}>
                {previewText || 'Loading text...'}
              </pre>
            )}
            {!['image', 'video', 'pdf', 'text'].includes(previewEntry.mimeCategory) && (
              <p style={{ color: 'var(--muted)' }}>
                Preview not available for this file type. Use Download above.
              </p>
            )}
          </div>
        </div>
      )}

      {isOnline && (
        <button
          className="fab"
          aria-label="Upload files"
          onClick={() => fileInputRef.current?.click()}
        >
          <Upload size={22} />
        </button>
      )}
    </div>
  );
};
