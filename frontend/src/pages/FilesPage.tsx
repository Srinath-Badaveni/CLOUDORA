import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertTriangle, ArrowUpDown, ChevronLeft, ChevronRight, Cloud, Download, Eye, FolderOpen, FolderPlus,
  Grid, List, Move, Pause, Pencil, RefreshCw, RotateCcw, Share2, ShieldCheck,
  SlidersHorizontal, Trash2, Upload, X, XCircle,
} from 'lucide-react';
import {
  downloadFromDriveDirect,
  triggerOnDemandDrivePull,
  uploadToDriveResumable,
} from '../utils/googleDriveClient';
import { getCachedEncryptedFile, putCachedEncryptedFile } from '../utils/localMediaCache';
import { evictCachedThumbnail } from '../utils/thumbLoader';
import { IncrementalSha256 } from '../utils/incrementalSha256';
import { apiFetch, formatBytes } from '../api/client';
import {
  computeBlindIndex,
  createDecryptStream,
  createEncryptStream,
  createZeroKnowledgeShare,
  decryptMetadata,
  decryptV2Chunk,
  E2EE_VERSION,
  E2EE_VERSION_V2,
  E2EE_VERSION_V3,
  encryptMetadata,
  encryptThumbnail,
  encryptV2Chunk,
  generateFileKey,
  getSodium,
  PLAIN_CHUNK_SIZE,
  SECRETSTREAM_ABYTES,
  toB64,
  unwrapFekWithVaultKey,
  unwrapFileKey,
  V2_CIPHER_CHUNK_SIZE,
  V2_OVERHEAD_BYTES,
  V2_PLAIN_CHUNK_SIZE,
  wrapFekWithVaultKey,
  wrapFileKey,
  zeroizeBytes,
} from '../crypto/e2ee';
import { extractPhotoUploadMetadata } from '../utils/exif';
import {
  decodeHeadTailBundle,
  encodeHeadTailBundle,
  inferVideoMime,
  PREVIEW_CLIP_DURATION_MS,
  probeVideoAndThumb,
} from '../utils/videoPreview';
import { canStreamVideoProgressive, createProgressiveVideoStream } from '../utils/videoStreamSession';
import { useVault } from '../crypto/vaultContext';
import { BottomSheet } from '../components/BottomSheet';
import { Button, IconButton } from '../components/Button';
import { Card, StatusPill } from '../components/Card';
import { SegmentedControl } from '../components/Chip';
import { EmptyState } from '../components/EmptyState';
import { FileCard } from '../components/FileCard';
import { FileRow } from '../components/FileRow';
import { SearchField } from '../components/SearchField';
import { FileGridSkeleton, FileListSkeleton } from '../components/Skeleton';
import { ProgressBar } from '../components/StorageRing';
import { useToast } from '../components/Toast';
import { VirtualList } from '../components/VirtualList';
import { Device, FileEntry } from '../types';

interface Props {
  devices: Device[];
  initialDeviceId?: string;
  initialVolume?: 'internal' | 'microsd';
  categoryFilter?: 'image' | 'video' | 'document' | null;
  title?: string;
  pendingCommandAction?: { type: 'upload' | 'new-folder'; nonce: number } | null;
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

const TEXT_LIKE_EXTS = /\.(txt|md|json|log|xml|yaml|yml|html|htm|css|js|ts|tsx|jsx|py|kt|java|sql|sh|ini|conf)$/i;
const SPREADSHEET_EXTS = /\.(xlsx|xls|xlsm|ods|csv)$/i;
const AUDIO_EXTS = /\.(mp3|wav|ogg|m4a|flac|aac)$/i;
const IMAGE_PREVIEW_EXTS = /\.(jpe?g|png|gif|webp|bmp|svg|avif|heic|heif)$/i;
const VIDEO_PREVIEW_EXTS = /\.(mp4|mkv|webm|mov|avi|m4v|3gp)$/i;

function isSpreadsheetEntry(e: FileEntry): boolean {
  return !e.isDir && SPREADSHEET_EXTS.test(e.name);
}
function isTextLikeEntry(e: FileEntry): boolean {
  return !e.isDir && !isSpreadsheetEntry(e) && (e.mimeCategory === 'text' || TEXT_LIKE_EXTS.test(e.name));
}
function isAudioEntry(e: FileEntry): boolean {
  return !e.isDir && (e.mimeCategory === 'audio' || AUDIO_EXTS.test(e.name));
}
function isPdfEntry(e: FileEntry): boolean {
  return !e.isDir && (e.mimeCategory === 'pdf' || /\.pdf$/i.test(e.name));
}
function isImagePreview(e: FileEntry): boolean {
  return !e.isDir && (e.mimeCategory === 'image' || IMAGE_PREVIEW_EXTS.test(e.name));
}
function isVideoPreview(e: FileEntry): boolean {
  return !e.isDir && (e.mimeCategory === 'video' || VIDEO_PREVIEW_EXTS.test(e.name));
}

type SortBy = 'name' | 'size' | 'modifiedAt' | 'type';

export const FilesPage: React.FC<Props> = ({
  devices,
  initialDeviceId,
  initialVolume = 'internal',
  categoryFilter = null,
  title = 'My Files',
  pendingCommandAction = null,
}) => {
  const activeDevices = useMemo(() => devices.filter((d) => d.status !== 'revoked'), [devices]);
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
  const [debouncedSearch, setDebouncedSearch] = useState('');
  const [sortBy, setSortBy] = useState<SortBy>('modifiedAt');
  const [sortOrder, setSortOrder] = useState<'asc' | 'desc'>('desc');
  const [gotoDate, setGotoDate] = useState('');
  const [dateFilterMode, setDateFilterMode] = useState<'exact' | 'upto'>('exact');
  const [sortMenuOpen, setSortMenuOpen] = useState(false);
  const [layout, setLayout] = useState<'list' | 'grid'>('grid');
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [uploadJobs, setUploadJobs] = useState<UploadJob[]>([]);
  const [autoRetry, setAutoRetry] = useState<boolean>(() => localStorage.getItem('cloudora_auto_retry') !== 'false');
  const [isDragging, setIsDragging] = useState(false);
  const [previewEntry, setPreviewEntry] = useState<FileEntry | null>(null);
  const [previewBlobUrl, setPreviewBlobUrl] = useState<string | null>(null);
  const [previewIsPartial, setPreviewIsPartial] = useState(false);
  const [previewSeekSec, setPreviewSeekSec] = useState(0);
  const previewStreamDestroyRef = useRef<(() => void) | null>(null);
  const previewLoadSeqRef = useRef(0);
  const [previewText, setPreviewText] = useState<string>('');
  const [downloadQualityTarget, setDownloadQualityTarget] = useState<FileEntry | null>(null);
  const fullVault = useVault();
  const {
    userId,
    status: vaultStatus,
    vrk,
    keyVersion,
    hierarchyInitialized,
    getActiveVaultForCategory,
    getVaultKeyById,
  } = useVault();

  const unwrapEntryFek = useCallback(
    async (
      entry: FileEntry,
      overrideWrappedFek?: string,
      overrideKeyVer?: number,
      overrideMeta?: {
        vaultId?: string;
        keyWrapNonce?: string;
        vaultKeyVersion?: number;
        encryptionVersion?: string;
      }
    ): Promise<Uint8Array> => {
      const wFek = overrideWrappedFek || entry.wrappedFek;
      const kVer = overrideKeyVer || entry.keyVersion || 1;
      const effVaultId = overrideMeta?.vaultId || entry.vaultId;
      const effWrapNonce = overrideMeta?.keyWrapNonce || entry.keyWrapNonce;
      const effVkVer = overrideMeta?.vaultKeyVersion || entry.vaultKeyVersion || kVer;
      const effEncVer = overrideMeta?.encryptionVersion || entry.encryptionVersion || E2EE_VERSION_V3;
      if (!entry.entryId || !wFek) {
        throw new Error('Missing wrapped FEK envelope');
      }
      if (effVaultId && effWrapNonce && userId) {
        const primaryFmt = effEncVer;
        const altFmt = primaryFmt === E2EE_VERSION_V2 ? E2EE_VERSION_V3 : E2EE_VERSION_V2;
        const verCandidates = Array.from(new Set([effVkVer, kVer]));
        let lastErr: unknown = null;
        for (const vTry of verCandidates) {
          const vk = getVaultKeyById(effVaultId, vTry);
          if (!vk) continue;
          try {
            for (const fmtTry of [primaryFmt, altFmt]) {
              try {
                return await unwrapFekWithVaultKey({
                  vaultKey: vk,
                  wrappedFileKey: wFek,
                  keyWrapNonce: effWrapNonce,
                  userId,
                  vaultId: effVaultId,
                  fileId: entry.entryId,
                  keyVersion: vTry,
                  encryptionVersion: fmtTry,
                });
              } catch (e) {
                lastErr = e;
              }
            }
          } finally {
            zeroizeBytes(vk);
          }
        }
        if (lastErr) throw lastErr instanceof Error ? lastErr : new Error('Key unwrap AEAD authentication failed');
        throw new Error(`Vault key missing for compartment ${effVaultId} v${effVkVer}`);
      }
      if (!vrk) throw new Error('Vault locked or missing legacy VRK');
      return unwrapFileKey(vrk, wFek, entry.entryId, kVer);
    },
    [userId, vrk, getVaultKeyById]
  );
  const [previewSheets, setPreviewSheets] = useState<{ name: string; rows: string[][] }[]>([]);
  const [activeSheetIdx, setActiveSheetIdx] = useState(0);
  const [sheetLoading, setSheetLoading] = useState(false);
  const [sheetError, setSheetError] = useState('');
  const [sheetEntry, setSheetEntry] = useState<FileEntry | null>(null);

  // Dialog states replacing browser prompt/confirm/alert
  const [newFolderOpen, setNewFolderOpen] = useState(false);
  const [newFolderName, setNewFolderName] = useState('');
  const [renameTarget, setRenameTarget] = useState<FileEntry | null>(null);
  const [renameValue, setRenameValue] = useState('');
  const [moveTarget, setMoveTarget] = useState<FileEntry | null>(null);
  const [moveValue, setMoveValue] = useState('');
  const [shareTargets, setShareTargets] = useState<FileEntry[] | null>(null);
  const [sharePasscode, setSharePasscode] = useState('');
  const [deleteTargets, setDeleteTargets] = useState<string[] | null>(null);
  const [gridCols, setGridCols] = useState(4);
  const [gridRowHeight, setGridRowHeight] = useState(252);

  const fileInputRef = useRef<HTMLInputElement>(null);
  const folderInputRef = useRef<HTMLInputElement>(null);
  const gridContainerRef = useRef<HTMLDivElement>(null);
  const pausedJobsRef = useRef<Set<string>>(new Set());
  const { showToast } = useToast();

  // Debounce search by 250ms
  useEffect(() => {
    const id = window.setTimeout(() => setDebouncedSearch(search), 250);
    return () => window.clearTimeout(id);
  }, [search]);

  useEffect(() => {
    setActiveCategory(categoryFilter || 'all');
  }, [categoryFilter]);

  useEffect(() => {
    if (!deviceId && activeDevices[0]?.id) {
      setDeviceId(activeDevices[0].id);
    }
  }, [activeDevices, deviceId]);

  useEffect(() => {
    if (!pendingCommandAction) return;
    if (pendingCommandAction.type === 'upload') {
      fileInputRef.current?.click();
    } else if (pendingCommandAction.type === 'new-folder') {
      setNewFolderName('');
      setNewFolderOpen(true);
    }
  }, [pendingCommandAction]);

  // Measure grid width for virtualized grid rows
  useEffect(() => {
    const el = gridContainerRef.current;
    if (!el || typeof ResizeObserver === 'undefined') return;
    const updateCols = (width: number) => {
      if (width <= 0) return;
      const minCard = width < 640 ? 156 : 204;
      const cols = Math.max(2, Math.floor((width + 16) / (minCard + 16)));
      const cardW = (width - (cols - 1) * 16) / cols;
      const cardH = Math.round(cardW * 0.75) + 64 + 16;
      setGridCols(cols);
      setGridRowHeight(Math.max(190, cardH));
    };
    updateCols(el.clientWidth);
    const obs = new ResizeObserver((items) => {
      for (const item of items) updateCols(item.contentRect.width);
    });
    obs.observe(el);
    return () => obs.disconnect();
  }, [layout, loading, entries.length]);

  const loadFiles = useCallback(async (forceRefresh = false) => {
    if (!deviceId) return;
    if (vaultStatus !== 'unlocked' || !vrk) {
      setEntries([]);
      return;
    }
    setLoading(true);
    setError('');
    try {
      const isCategoryFiltered = activeCategory !== 'all';
      const parentId = !isCategoryFiltered && currentPath ? await computeBlindIndex(vrk, currentPath) : 'root';
      const qs = new URLSearchParams({
        deviceId,
        volumeKey,
        parentId,
        ...(currentPath ? { legacyPath: currentPath } : {}),
        recursive: isCategoryFiltered || Boolean(debouncedSearch.trim()) ? 'true' : 'false',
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
      const decrypted: FileEntry[] = [];
      for (const raw of data.entries || []) {
        if ((raw.encryptionVersion === 'e2ee-v1' || raw.encryptionVersion === 'e2ee-v2' || raw.encryptionVersion === 'e2ee-v3') && raw.encryptedMeta && raw.entryId) {
          try {
            const meta = await decryptMetadata(vrk, raw.encryptedMeta, raw.entryId);
            decrypted.push({
              ...raw,
              name: meta.name,
              relativePath: meta.relativePath,
              mimeCategory: meta.mimeCategory,
              size: meta.size,
              modifiedAt: meta.modifiedAt || raw.modifiedAt,
            });
          } catch {
            // Skip entries encrypted under a rotated key this device cannot unwrap
          }
        } else if (raw.name && raw.relativePath) {
          decrypted.push(raw);
        }
      }

      let list = decrypted;
      if (debouncedSearch.trim()) {
        const q = debouncedSearch.trim().toLowerCase();
        list = list.filter((e) => (e.name ?? '').toLowerCase().includes(q));
      }
      if (isCategoryFiltered) {
        list = list.filter((e) => {
          if (e.isDir) return false;
          if (activeCategory === 'document') {
            return ['pdf', 'text', 'document'].includes(e.mimeCategory);
          }
          return e.mimeCategory === activeCategory;
        });
      }
      if (gotoDate) {
        list = list.filter((e) => {
          if (e.isDir || !e.modifiedAt) return false;
          const d = new Date(e.modifiedAt);
          if (Number.isNaN(d.getTime())) return false;
          const localYmd = `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
          return dateFilterMode === 'exact' ? localYmd === gotoDate : localYmd <= gotoDate;
        });
      }
      const mult = sortOrder === 'desc' ? -1 : 1;
      list = [...list].sort((a, b) => {
        const dirDiff = (a.isDir ? 0 : 1) - (b.isDir ? 0 : 1);
        if (dirDiff !== 0) return dirDiff;
        if (sortBy === 'size') return (a.size - b.size) * mult;
        if (sortBy === 'modifiedAt') {
          return (new Date(a.modifiedAt || 0).getTime() - new Date(b.modifiedAt || 0).getTime()) * mult;
        }
        if (sortBy === 'type') return a.mimeCategory.localeCompare(b.mimeCategory) * mult;
        return a.name.localeCompare(b.name, undefined, { sensitivity: 'base' }) * mult;
      });
      setEntries(list);
      setStale(Boolean(data.stale));
      setSelected(new Set());
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to load files');
    } finally {
      setLoading(false);
    }
  }, [deviceId, volumeKey, currentPath, debouncedSearch, sortBy, sortOrder, activeCategory, gotoDate, dateFilterMode, vaultStatus, vrk]);

  useEffect(() => {
    loadFiles();
  }, [loadFiles]);

  const selectedDevice = activeDevices.find((d) => d.id === deviceId);
  const isOnline = selectedDevice?.status === 'online';

  const updateJob = (jobId: string, patch: Partial<UploadJob>) => {
    setUploadJobs((prev) => prev.map((j) => (j.id === jobId ? { ...j, ...patch } : j)));
  };

  const pendingThumbPackRef = useRef<Array<{ entryId: string; encryptedThumb: string }>>([]);
  const thumbFlushTimerRef = useRef<number | null>(null);

  const flushThumbPackBatch = async (targetDeviceId = deviceId, targetVolumeKey = volumeKey) => {
    if (thumbFlushTimerRef.current !== null) {
      window.clearTimeout(thumbFlushTimerRef.current);
      thumbFlushTimerRef.current = null;
    }
    const batch = pendingThumbPackRef.current.splice(0, pendingThumbPackRef.current.length);
    if (batch.length === 0 || !targetDeviceId) return;

    const enc = new TextEncoder();
    const parts: Uint8Array[] = [];
    const packItems: Array<{ entryId: string; offset: number; length: number }> = [];
    let offset = 0;
    for (const item of batch) {
      const bytes = enc.encode(item.encryptedThumb);
      parts.push(bytes);
      packItems.push({ entryId: item.entryId, offset, length: bytes.length });
      offset += bytes.length;
    }
    const packBytes = new Uint8Array(offset);
    let cursor = 0;
    for (const p of parts) {
      packBytes.set(p, cursor);
      cursor += p.length;
    }

    try {
      const ticketRes = await apiFetch<{
        provider: string;
        accountId?: string;
        sessionUri?: string;
      }>('/api/files/thumbnail/ticket', {
        method: 'POST',
        body: JSON.stringify({
          deviceId: targetDeviceId,
          volumeKey: targetVolumeKey,
          fileName: `thumb_pack_web_${Date.now()}.cldt`,
          encryptedSize: packBytes.length,
        }),
      }).catch(() => null);

      if (ticketRes?.provider === 'gdrive' && ticketRes.sessionUri && ticketRes.accountId) {
        const up = await uploadToDriveResumable(ticketRes.sessionUri, packBytes);
        await apiFetch('/api/files/thumbnail', {
          method: 'POST',
          body: JSON.stringify({
            deviceId: targetDeviceId,
            volumeKey: targetVolumeKey,
            driveAccountId: ticketRes.accountId,
            thumbPackDriveId: up.id,
            packSize: packBytes.length,
            packItems,
          }),
        });
        return;
      }
    } catch {
      // Fall back to Mongo thumbnail batch if Drive upload fails
    }

    await apiFetch('/api/files/thumbnail', {
      method: 'POST',
      body: JSON.stringify({
        deviceId: targetDeviceId,
        volumeKey: targetVolumeKey,
        thumbItems: batch,
      }),
    });
  };

  const uploadEncryptedThumbBytes = async (thumbPlainBytes: Uint8Array, fileId: string) => {
    if (!vrk) return;
    const encryptedThumb = await encryptThumbnail(vrk, thumbPlainBytes, fileId);
    pendingThumbPackRef.current.push({ entryId: fileId, encryptedThumb });
    if (pendingThumbPackRef.current.length >= 25) {
      await flushThumbPackBatch(deviceId, volumeKey);
      return;
    }
    if (thumbFlushTimerRef.current === null) {
      thumbFlushTimerRef.current = window.setTimeout(() => {
        void flushThumbPackBatch(deviceId, volumeKey);
      }, 1500);
    }
  };

  const createEncryptedThumbIfImage = async (file: File, fileId: string) => {
    if (!vrk || !file.type.startsWith('image/')) return;
    try {
      const bmp = await createImageBitmap(file);
      const max = 240;
      const ratio = Math.min(1, max / Math.max(bmp.width, bmp.height));
      const w = Math.max(1, Math.round(bmp.width * ratio));
      const h = Math.max(1, Math.round(bmp.height * ratio));
      const canvas = document.createElement('canvas');
      canvas.width = w;
      canvas.height = h;
      const ctx = canvas.getContext('2d');
      if (!ctx) return;
      ctx.drawImage(bmp, 0, 0, w, h);
      bmp.close();
      const blob = await new Promise<Blob | null>((r) => canvas.toBlob(r, 'image/jpeg', 0.72));
      if (!blob) return;
      const bytes = new Uint8Array(await blob.arrayBuffer());
      await uploadEncryptedThumbBytes(bytes, fileId);
    } catch {
      // ignore non-critical thumbnail failure
    }
  };

  const inferCategory = (name: string): string => {
    if (IMAGE_PREVIEW_EXTS.test(name)) return 'image';
    if (VIDEO_PREVIEW_EXTS.test(name)) return 'video';
    if (AUDIO_EXTS.test(name)) return 'audio';
    if (/\.pdf$/i.test(name)) return 'pdf';
    if (TEXT_LIKE_EXTS.test(name) || SPREADSHEET_EXTS.test(name)) return 'text';
    return 'file';
  };

  const runChunkedUpload = async (job: UploadJob) => {
    if (vaultStatus !== 'unlocked' || !vrk) {
      updateJob(job.id, { status: 'failed', error: 'Vault locked: unlock E2EE vault before uploading' });
      showToast('Unlock E2EE vault before uploading files', 'danger');
      return;
    }

    pausedJobsRef.current.delete(job.id);
    updateJob(job.id, { status: 'uploading', error: undefined });

    let transferId = job.transferId;
    let plainOffset = job.offset;
    let chunkIndex = job.chunkIndex;
    const plainChunkSize = PLAIN_CHUNK_SIZE;

    try {
      const s = await getSodium();
      const fileId = toB64(s.randombytes_buf(16));
      const fek = await generateFileKey();
      const mimeCat = inferCategory(job.file.name);
      const activeVault = hierarchyInitialized ? getActiveVaultForCategory(mimeCat) : null;
      if (hierarchyInitialized && userId && !activeVault) {
        throw new Error('Category vault key is locked: unlock your E2EE vault before uploading');
      }
      const hasV3Vault = Boolean(activeVault && userId);
      const effectiveKeyVersion = activeVault ? activeVault.keyVersion : keyVersion;
      const useV3Stream = Boolean(hasV3Vault && mimeCat !== 'video');
      const targetUploadFormat = hasV3Vault ? E2EE_VERSION_V3 : E2EE_VERSION_V2;
      const stream = await createEncryptStream(fek, fileId, effectiveKeyVersion);
      const wkRel =
        (job.file as File & { relativePath?: string; webkitRelativePath?: string }).webkitRelativePath ||
        (job.file as File & { relativePath?: string }).relativePath ||
        '';
      const subFolder = wkRel.includes('/') ? wkRel.split('/').slice(0, -1).join('/') : '';
      const effectiveParentPath = currentPath
        ? (subFolder ? `${currentPath}/${subFolder}` : currentPath)
        : subFolder;
      const relPath = effectiveParentPath ? `${effectiveParentPath}/${job.file.name}` : job.file.name;
      const parentId = effectiveParentPath ? await computeBlindIndex(vrk, effectiveParentPath) : 'root';
      const photoMeta = await extractPhotoUploadMetadata(job.file);
      const encryptedMeta = await encryptMetadata(
        vrk,
        {
          name: job.file.name,
          relativePath: relPath,
          parentPath: effectiveParentPath,
          mimeCategory: mimeCat,
          size: job.file.size,
          modifiedAt: new Date(job.file.lastModified || Date.now()).toISOString(),
          ...(photoMeta.takenAt ? { takenAt: photoMeta.takenAt } : {}),
          uploadedAt: new Date().toISOString(),
          ...(photoMeta.width ? { width: photoMeta.width } : {}),
          ...(photoMeta.height ? { height: photoMeta.height } : {}),
          ...(photoMeta.cameraMake ? { cameraMake: photoMeta.cameraMake } : {}),
          ...(photoMeta.cameraModel ? { cameraModel: photoMeta.cameraModel } : {}),
          ...(photoMeta.gpsLat !== undefined ? { gpsLat: photoMeta.gpsLat } : {}),
          ...(photoMeta.gpsLon !== undefined ? { gpsLon: photoMeta.gpsLon } : {}),
          ...(photoMeta.locationLabel ? { locationLabel: photoMeta.locationLabel } : {}),
          ...(photoMeta.blurDataUrl ? { blurDataUrl: photoMeta.blurDataUrl } : {}),
          ...(photoMeta.isScreenshot ? { isScreenshot: true } : {}),
        },
        fileId
      );
      let wrappedFek: string;
      let keyWrapNonce = '';
      let vaultId = '';
      if (activeVault && userId) {
        try {
          const wrapped = await wrapFekWithVaultKey({
            vaultKey: activeVault.vaultKey,
            fek,
            userId,
            vaultId: activeVault.vaultId,
            fileId,
            keyVersion: activeVault.keyVersion,
            encryptionVersion: targetUploadFormat,
          });
          wrappedFek = wrapped.wrappedFileKey;
          keyWrapNonce = wrapped.keyWrapNonce;
          vaultId = activeVault.vaultId;
        } finally {
          zeroizeBytes(activeVault.vaultKey);
        }
      } else {
        wrappedFek = await wrapFileKey(vrk, fek, fileId, keyVersion);
      }

      const FULL_VIDEO_CACHE_LIMIT = 40 * 1024 * 1024;
      const uploadVideoB2PreviewAndThumb = async (
        file: File,
        fId: string,
        fKey: Uint8Array,
        headChunks: Array<{ index: number; bytes: Uint8Array }>,
        tailChunk: { index: number; bytes: Uint8Array } | null
      ) => {
        const probe = await probeVideoAndThumb(file);
        try {
          const b2Stat = await apiFetch<{ enabled: boolean; videoCacheAllowed?: boolean }>('/api/transfers/video-cache/status');
          if (b2Stat.enabled && b2Stat.videoCacheAllowed && headChunks.length > 0) {
            const isSmall360 =
              probe.height > 0 &&
              probe.height <= 360 &&
              probe.durationMs > 0 &&
              probe.durationMs <= PREVIEW_CLIP_DURATION_MS;
            const isFullOriginalBundle = !isSmall360 && file.size <= FULL_VIDEO_CACHE_LIMIT && !tailChunk;
            let uploadIsPreview = false;
            let bundleItems: Array<{ index: number; bytes: Uint8Array }>;
            if (isSmall360) {
              const prevList: Array<{ index: number; bytes: Uint8Array }> = [];
              let pOff = 0;
              let pIdx = 0;
              while (pOff < file.size) {
                const pEnd = Math.min(file.size, pOff + V2_PLAIN_CHUNK_SIZE);
                const pPlain = new Uint8Array(await file.slice(pOff, pEnd).arrayBuffer());
                const pCt = await encryptV2Chunk(fKey, `prev_${fId}`, effectiveKeyVersion, pIdx, pPlain);
                prevList.push({ index: pIdx, bytes: pCt });
                pOff = pEnd;
                pIdx += 1;
              }
              bundleItems = prevList;
              uploadIsPreview = prevList.length > 0;
            } else {
              bundleItems = [...headChunks, ...(tailChunk ? [tailChunk] : [])];
            }

            const htBytes = encodeHeadTailBundle(bundleItems);
            const isPartialCache = !uploadIsPreview && !isFullOriginalBundle;
            const htInit = await apiFetch<{
              alreadyExists?: boolean;
              provider?: string;
              accountId?: string;
              driveFileId?: string;
              sessionUri?: string;
              headKey?: string;
              uploadUrl?: string;
            }>('/api/transfers/video-cache/headtail-init', {
              method: 'POST',
              body: JSON.stringify({ deviceId, volumeKey, fileId: fId, headTailSize: htBytes.length }),
            });

            if (htInit.provider === 'gdrive' && htInit.sessionUri && htInit.accountId) {
              const upDrive = await uploadToDriveResumable(htInit.sessionUri, new Uint8Array(htBytes));
              await apiFetch('/api/transfers/video-cache/headtail-complete', {
                method: 'POST',
                body: JSON.stringify({
                  deviceId,
                  volumeKey,
                  fileId: fId,
                  provider: 'gdrive',
                  driveAccountId: htInit.accountId,
                  driveFileId: upDrive.id || htInit.driveFileId || '',
                  headSize: htBytes.length,
                  headChunkCount: uploadIsPreview || isFullOriginalBundle ? bundleItems.length : headChunks.length,
                  tailChunkIndex: uploadIsPreview || isFullOriginalBundle ? -1 : (tailChunk?.index ?? -1),
                  isPreview: uploadIsPreview,
                  isPartialPreview: isPartialCache,
                }),
              });
            } else if (htInit.uploadUrl && htInit.headKey) {
              let putOk = false;
              let putStatus = 0;
              try {
                const putResp = await fetch(htInit.uploadUrl, {
                  method: 'PUT',
                  headers: { 'Content-Type': 'application/octet-stream' },
                  body: new Uint8Array(htBytes),
                });
                putOk = putResp.ok;
                putStatus = putResp.status;
              } catch {
                putOk = false;
              }
              if (!putOk) {
                const proxyQs = new URLSearchParams({
                  provider: htInit.provider || 'b2_emergency',
                  headKey: htInit.headKey,
                });
                const proxyResp = await fetch(`/api/transfers/video-cache/proxy-upload?${proxyQs.toString()}`, {
                  method: 'PUT',
                  credentials: 'include',
                  headers: { 'Content-Type': 'application/octet-stream' },
                  body: new Uint8Array(htBytes),
                });
                if (!proxyResp.ok) {
                  throw new Error(`HeadTail PUT failed (${putStatus || proxyResp.status})`);
                }
              }
              await apiFetch('/api/transfers/video-cache/headtail-complete', {
                method: 'POST',
                body: JSON.stringify({
                  deviceId,
                  volumeKey,
                  fileId: fId,
                  provider: htInit.provider || 'b2_emergency',
                  headKey: htInit.headKey,
                  headSize: htBytes.length,
                  headChunkCount: uploadIsPreview || isFullOriginalBundle ? bundleItems.length : headChunks.length,
                  tailChunkIndex: uploadIsPreview || isFullOriginalBundle ? -1 : (tailChunk?.index ?? -1),
                  isPreview: uploadIsPreview,
                  isPartialPreview: isPartialCache,
                }),
              });
            }
          }
        } catch (vcErr) {
          console.warn('[video_cache] failed to store video cache on upload:', vcErr);
        }

        if (probe.thumbnailBytes) {
          try {
            await uploadEncryptedThumbBytes(probe.thumbnailBytes, fId);
          } catch {
            // non-critical thumbnail failure
          }
        }
      };

      let lastCloudSkipReason = '';
      const stageViaCloud = async (isOnlineFallback: boolean): Promise<boolean> => {
        const plainHasher = new IncrementalSha256();
        const cipherParts: Blob[] = [];
        const headChunks: Array<{ index: number; bytes: Uint8Array }> = [];
        let tailChunk: { index: number; bytes: Uint8Array } | null = null;
        let totalCipherLen = 0;
        const stageStream = useV3Stream ? await createEncryptStream(fek, fileId, effectiveKeyVersion) : null;
        if (stageStream) {
          let off = 0;
          let idx = 0;
          while (off < job.file.size || (job.file.size === 0 && idx === 0)) {
            const end = Math.min(job.file.size, off + PLAIN_CHUNK_SIZE);
            const plainChunk = new Uint8Array(await job.file.slice(off, end).arrayBuffer());
            plainHasher.update(plainChunk);
            const isFinal = end >= job.file.size;
            const ct = stageStream.encryptChunk(plainChunk, idx, isFinal);
            const cipherBuffer = new ArrayBuffer(ct.byteLength);
            new Uint8Array(cipherBuffer).set(ct);
            cipherParts.push(new Blob([cipherBuffer]));
            totalCipherLen += ct.length;
            off = end;
            idx += 1;
            if (job.file.size === 0) break;
          }
        } else {
          let off = 0;
          let idx = 0;
          while (off < job.file.size || (job.file.size === 0 && idx === 0)) {
            const end = Math.min(job.file.size, off + V2_PLAIN_CHUNK_SIZE);
            const plainChunk = new Uint8Array(await job.file.slice(off, end).arrayBuffer());
            plainHasher.update(plainChunk);
            const ct = await encryptV2Chunk(fek, fileId, effectiveKeyVersion, idx, plainChunk);
            if (mimeCat === 'video') {
              if (job.file.size <= FULL_VIDEO_CACHE_LIMIT || idx < 4) headChunks.push({ index: idx, bytes: ct });
              else tailChunk = { index: idx, bytes: ct };
            }
            const cipherBuffer = new ArrayBuffer(ct.byteLength);
            new Uint8Array(cipherBuffer).set(ct);
            cipherParts.push(new Blob([cipherBuffer]));
            totalCipherLen += ct.length;
            off = end;
            idx += 1;
            if (job.file.size === 0) break;
          }
        }
        const plainSha256 = plainHasher.digestHex();
        const cipherBlob = new Blob(cipherParts, { type: 'text/plain' });

        const jobResp = await apiFetch<{
          job?: { id: string; status?: string };
          provider?: string;
          uploadUrl?: string;
          waiting?: boolean;
          fallbackToRelay?: boolean;
          reason?: string;
          deduplicated?: boolean;
        }>(
          '/api/delivery/jobs',
          {
            method: 'POST',
            body: JSON.stringify({
              sourceDeviceId: 'web-client',
              destDeviceId: deviceId,
              volumeKey,
              fileId,
              parentId,
              encryptionVersion: targetUploadFormat,
              keyVersion: effectiveKeyVersion,
              vaultKeyVersion: activeVault ? activeVault.keyVersion : effectiveKeyVersion,
              wrappedFek,
              ...(keyWrapNonce ? { keyWrapNonce } : {}),
              ...(vaultId ? { vaultId } : {}),
              frameSize: useV3Stream ? PLAIN_CHUNK_SIZE : V2_PLAIN_CHUNK_SIZE,
              integrityHash: plainSha256,
              streamHeader: stageStream ? stageStream.headerB64 : '',
              encryptedMeta,
              plainSize: job.file.size,
              encryptedSize: totalCipherLen,
              plainSha256,
              mimeCategory: mimeCat,
              mediaKind: mimeCat === 'image' ? 'photo' : mimeCat === 'video' ? 'video' : mimeCat === 'document' ? 'document' : 'other',
              ...(photoMeta.takenAt ? { takenAt: photoMeta.takenAt } : {}),
              ...(photoMeta.isScreenshot ? { isScreenshot: true } : {}),
              ...(photoMeta.width ? { width: photoMeta.width } : {}),
              ...(photoMeta.height ? { height: photoMeta.height } : {}),
              tzOffsetMinutes: new Date().getTimezoneOffset(),
              onlineDirectProbe: isOnlineFallback,
              idempotencyKey: `${deviceId}:${volumeKey}:${relPath}:${job.file.size}`,
            }),
          }
        );
        if (jobResp.waiting) {
          if (isOnlineFallback) {
            lastCloudSkipReason = jobResp.reason || '';
            return false;
          }
          throw new Error(jobResp.reason || 'Staging storage unavailable (queued as WAITING_FOR_STORAGE)');
        }
        const jobId = jobResp.job?.id || '';
        if (!jobId) {
          if (isOnlineFallback) return false;
          throw new Error('Missing delivery job ID');
        }
        updateJob(job.id, { offset: Math.floor(job.file.size * 0.5), transferId: jobId });

        if (jobResp.deduplicated && !jobResp.uploadUrl) {
          updateJob(job.id, { status: 'completed', offset: job.file.size, error: undefined });
          showToast(`${job.file.name} already staged for delivery`, 'info');
          loadFiles();
          return true;
        }
        if (!jobResp.uploadUrl) {
          if (isOnlineFallback) return false;
          throw new Error('Missing staging upload URL from server');
        }

        let putOk = false;
        let putStatus = 0;
        let uploadedDriveFileId = '';
        if (jobResp.provider === 'gdrive' && jobResp.uploadUrl) {
          try {
            const driveUploaded = await uploadToDriveResumable(
              jobResp.uploadUrl,
              cipherBlob,
              (doneBytes, _tot) => {
                updateJob(job.id, { offset: Math.min(job.file.size, Math.floor(doneBytes * 0.9)) });
              }
            );
            uploadedDriveFileId = driveUploaded.id || '';
            putOk = true;
          } catch (err) {
            const detail = err instanceof Error ? err.message : 'network error';
            throw new Error(`Direct Google Drive upload failed (${detail}). Render relay fallback is disabled.`);
          }
        } else {
          try {
            const putResp = await fetch(jobResp.uploadUrl, {
              method: 'PUT',
              headers: { 'Content-Type': 'text/plain' },
              body: cipherBlob,
            });
            putOk = putResp.ok;
            putStatus = putResp.status;
          } catch {
            putOk = false;
          }
          if (!putOk) {
            throw new Error(`Direct cloud staging upload failed (${putStatus || 'network error'}). Render relay fallback is disabled.`);
          }
        }
        await apiFetch(`/api/delivery/jobs/${encodeURIComponent(jobId)}/staged`, {
          method: 'POST',
          body: JSON.stringify(uploadedDriveFileId ? { driveFileId: uploadedDriveFileId } : {}),
        });

        if (mimeCat === 'video') {
          await uploadVideoB2PreviewAndThumb(job.file, fileId, fek, headChunks, tailChunk);
        } else {
          await createEncryptedThumbIfImage(job.file, fileId);
        }

        updateJob(job.id, { status: 'completed', offset: job.file.size, error: undefined });
        showToast(
          isOnlineFallback
            ? `Uploaded ${job.file.name} via ${jobResp.provider} (0 Render bandwidth — delivering to Agent)`
            : `${job.file.name} staged on ${jobResp.provider} for automatic delivery when online`,
          isOnlineFallback ? 'ok' : 'info'
        );
        loadFiles();
        return true;
      };

      const stageOffline = async () => {
        await stageViaCloud(false);
      };

      if (!isOnline) {
        await stageOffline();
        return;
      }

      // Option 2: Zero-Render Online Uploads -> upload into Cloud first only when explicitly enabled
      const routingUsage = await apiFetch<{
        routing?: { zeroRenderOnlineUploads?: boolean; hasLruCacheProvider?: boolean };
      }>('/api/delivery/usage').catch(() => null);
      const useCloudUpload = routingUsage?.routing?.zeroRenderOnlineUploads !== false;
      if (useCloudUpload) {
        const directOk = await stageViaCloud(true);
        if (directOk) return;
        throw new Error(
          lastCloudSkipReason
            ? `Direct cloud upload could not be completed: ${lastCloudSkipReason}. Render file relay is disabled; retry after checking cloud-provider configuration.`
            : 'Direct cloud upload could not be completed. Render file relay is disabled; retry after checking cloud-provider configuration.'
        );
      }

      if (mimeCat === 'video') {
        const v2NumChunks = job.file.size === 0 ? 1 : Math.ceil(job.file.size / V2_PLAIN_CHUNK_SIZE);
        const v2CipherSize = job.file.size + v2NumChunks * V2_OVERHEAD_BYTES;

        let initRes: { transferId: string };
        try {
          initRes = await apiFetch<{ transferId: string }>(
            '/api/transfers/upload/init',
            {
              method: 'POST',
              body: JSON.stringify({
                deviceId,
                volumeKey,
                fileId,
                parentId,
                encryptionVersion: targetUploadFormat,
                wrappedFek,
                ...(keyWrapNonce ? { keyWrapNonce } : {}),
                ...(vaultId ? { vaultId } : {}),
                frameSize: V2_PLAIN_CHUNK_SIZE,
                streamHeader: '',
                encryptedMeta,
                keyVersion: effectiveKeyVersion,
                vaultKeyVersion: activeVault ? activeVault.keyVersion : effectiveKeyVersion,
                totalSize: v2CipherSize,
                plainSize: job.file.size,
                chunkSize: V2_PLAIN_CHUNK_SIZE,
              }),
            }
          );
        } catch (initErr) {
          const msg = initErr instanceof Error ? initErr.message : '';
          if (/offline|503/i.test(msg)) {
            await stageOffline();
            return;
          }
          throw initErr;
        }
        transferId = initRes.transferId;
        updateJob(job.id, { transferId, offset: 0, chunkSize: V2_PLAIN_CHUNK_SIZE });

        const headChunks: Array<{ index: number; bytes: Uint8Array }> = [];
        let tailChunk: { index: number; bytes: Uint8Array } | null = null;
        let batchParts: Uint8Array[] = [];
        let batchLen = 0;
        let cipherOffset = 0;
        let batchIdx = 0;

        const flushBatch = async () => {
          if (batchParts.length === 0) return;
          const batchBytes = new Uint8Array(batchLen);
          let pos = 0;
          for (const p of batchParts) {
            batchBytes.set(p, pos);
            pos += p.length;
          }
          const qs = new URLSearchParams({
            transferId: transferId!,
            offset: String(cipherOffset),
            chunkIndex: String(batchIdx),
          });
          const resp = await fetch(`/api/transfers/upload/chunk?${qs.toString()}`, {
            method: 'POST',
            credentials: 'include',
            headers: { 'Content-Type': 'application/octet-stream' },
            body: batchBytes,
          });
          if (!resp.ok) {
            const d = await resp.json().catch(() => ({}));
            throw new Error(d.error || `Video chunk failed (${resp.status})`);
          }
          cipherOffset += batchBytes.length;
          batchIdx += 1;
          batchParts = [];
          batchLen = 0;
        };

        while (plainOffset < job.file.size || (job.file.size === 0 && chunkIndex === 0)) {
          if (pausedJobsRef.current.has(job.id)) {
            updateJob(job.id, { status: 'paused', offset: plainOffset, chunkIndex, transferId });
            return;
          }
          const end = Math.min(job.file.size, plainOffset + V2_PLAIN_CHUNK_SIZE);
          const plainBuf = new Uint8Array(await job.file.slice(plainOffset, end).arrayBuffer());
          const t0 = performance.now();
          const ct = await encryptV2Chunk(fek, fileId, effectiveKeyVersion, chunkIndex, plainBuf);
          if (job.file.size <= FULL_VIDEO_CACHE_LIMIT || chunkIndex < 4) {
            headChunks.push({ index: chunkIndex, bytes: ct });
          } else {
            tailChunk = { index: chunkIndex, bytes: ct };
          }
          batchParts.push(ct);
          batchLen += ct.length;
          plainOffset = end;
          chunkIndex += 1;
          if (batchParts.length >= 4) {
            await flushBatch();
          }
          const dtSec = Math.max(0.05, (performance.now() - t0) / 1000);
          updateJob(job.id, { offset: plainOffset, chunkIndex, speedBps: ct.length / dtSec, transferId });
          if (job.file.size === 0) break;
        }
        await flushBatch();

        await apiFetch('/api/transfers/upload/finish', {
          method: 'POST',
          body: JSON.stringify({ transferId }),
        });

        await uploadVideoB2PreviewAndThumb(job.file, fileId, fek, headChunks, tailChunk);

        updateJob(job.id, { status: 'completed', offset: job.file.size, speedBps: 0 });
        showToast(`Encrypted & uploaded ${job.file.name} (${targetUploadFormat})`, 'ok');
        loadFiles();
        return;
      }

      const activePlainChunkSize = useV3Stream ? PLAIN_CHUNK_SIZE : V2_PLAIN_CHUNK_SIZE;
      const chunkOverhead = useV3Stream ? SECRETSTREAM_ABYTES : V2_OVERHEAD_BYTES;
      const numChunks = job.file.size === 0 ? 1 : Math.ceil(job.file.size / activePlainChunkSize);
      const expectedCipherSize = job.file.size + numChunks * chunkOverhead;

      if (!transferId) {
        let initRes: { transferId: string; offset: number; chunkSize: number };
        try {
          initRes = await apiFetch<{ transferId: string; offset: number; chunkSize: number }>(
            '/api/transfers/upload/init',
            {
              method: 'POST',
              body: JSON.stringify({
                deviceId,
                volumeKey,
                fileId,
                parentId,
                encryptionVersion: targetUploadFormat,
                wrappedFek,
                ...(keyWrapNonce ? { keyWrapNonce } : {}),
                ...(vaultId ? { vaultId } : {}),
                frameSize: activePlainChunkSize,
                streamHeader: useV3Stream ? stream.headerB64 : '',
                encryptedMeta,
                keyVersion: effectiveKeyVersion,
                vaultKeyVersion: activeVault ? activeVault.keyVersion : effectiveKeyVersion,
                totalSize: expectedCipherSize,
                plainSize: job.file.size,
                chunkSize: activePlainChunkSize,
              }),
            }
          );
        } catch (initErr) {
          const msg = initErr instanceof Error ? initErr.message : '';
          if (/offline|503/i.test(msg)) {
            await stageOffline();
            return;
          }
          throw initErr;
        }
        transferId = initRes.transferId;
        plainOffset = 0;
        chunkIndex = 0;
        updateJob(job.id, { transferId, offset: 0, chunkSize: activePlainChunkSize });
      }

      let cipherOffset = 0;
      while (plainOffset < job.file.size || (job.file.size === 0 && chunkIndex === 0)) {
        if (pausedJobsRef.current.has(job.id)) {
          updateJob(job.id, { status: 'paused', offset: plainOffset, chunkIndex, transferId });
          return;
        }

        const end = Math.min(job.file.size, plainOffset + activePlainChunkSize);
        const plainBuf = new Uint8Array(await job.file.slice(plainOffset, end).arrayBuffer());
        const isFinal = end >= job.file.size;
        const cipherBytes = useV3Stream
          ? stream.encryptChunk(plainBuf, chunkIndex, isFinal)
          : await encryptV2Chunk(fek, fileId, effectiveKeyVersion, chunkIndex, plainBuf);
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
              offset: String(cipherOffset),
              chunkIndex: String(chunkIndex),
            });
            const resp = await fetch(`/api/transfers/upload/chunk?${qs.toString()}`, {
              method: 'POST',
              credentials: 'include',
              headers: { 'Content-Type': 'application/octet-stream' },
              body: new Uint8Array(cipherBytes),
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
        const speedBps = cipherBytes.length / dtSec;
        plainOffset = end;
        cipherOffset += cipherBytes.length;
        chunkIndex += 1;
        updateJob(job.id, { offset: plainOffset, chunkIndex, speedBps, transferId });
        if (job.file.size === 0) break;
      }

      await apiFetch('/api/transfers/upload/finish', {
        method: 'POST',
        body: JSON.stringify({ transferId }),
      });

      await createEncryptedThumbIfImage(job.file, fileId);
      updateJob(job.id, { status: 'completed', offset: job.file.size, speedBps: 0 });
      showToast(`Encrypted & uploaded ${job.file.name}`, 'ok');
      loadFiles();
    } catch (err) {
      updateJob(job.id, {
        status: 'failed',
        offset: plainOffset,
        chunkIndex,
        transferId,
        speedBps: 0,
        error: err instanceof Error ? err.message : 'Upload failed',
      });
    }
  };

  const handleUpload = async (files: FileList | File[] | null, skipExisting = true) => {
    const fileList = files ? Array.from(files) : [];
    if (fileList.length === 0 || !deviceId) return;
    const getRelPath = (f: File) =>
      (f as File & { relativePath?: string; webkitRelativePath?: string }).webkitRelativePath ||
      (f as File & { relativePath?: string }).relativePath ||
      '';
    setError('');
    const existingMap = new Map(entries.filter((e) => !e.isDir).map((e) => [e.name, e.size]));
    const existingRelMap = new Map<string, number>();
    const hasFolderUpload = fileList.some((f) => getRelPath(f).includes('/'));
    if (hasFolderUpload && vrk) {
      try {
        for (let pg = 1; pg <= 10; pg += 1) {
          const recQs = new URLSearchParams({
            deviceId,
            volumeKey,
            recursive: 'true',
            page: String(pg),
            pageSize: '500',
          });
          const recData = await apiFetch<{ entries: Array<{ entryId: string; isDir: boolean; size: number; plainSize?: number; encryptionVersion?: string; encryptedMeta?: string; relativePath?: string }> }>(
            `/api/files/list?${recQs.toString()}`
          );
          const batch = recData.entries || [];
          for (const raw of batch) {
            if (raw.isDir) continue;
            if ((raw.encryptionVersion === 'e2ee-v1' || raw.encryptionVersion === 'e2ee-v2' || raw.encryptionVersion === 'e2ee-v3') && raw.encryptedMeta && raw.entryId) {
              try {
                const meta = await decryptMetadata(vrk, raw.encryptedMeta, raw.entryId);
                if (meta.relativePath) {
                  existingRelMap.set(meta.relativePath, meta.size ?? raw.plainSize ?? raw.size);
                }
              } catch {
                // ignore unreadable metadata
              }
            } else if (raw.relativePath) {
              existingRelMap.set(raw.relativePath, raw.plainSize ?? raw.size);
            }
          }
          if (batch.length < 500) break;
        }
      } catch {
        // fallback to current-directory existingMap
      }
    }
    const seenBatch = new Set<string>();
    let skippedCount = 0;
    const filtered = fileList.filter((f) => {
      const wkRel = getRelPath(f);
      const subFolder = wkRel.includes('/') ? wkRel.split('/').slice(0, -1).join('/') : '';
      const effParent = currentPath ? (subFolder ? `${currentPath}/${subFolder}` : currentPath) : subFolder;
      const effRel = effParent ? `${effParent}/${f.name}` : f.name;
      const batchKey = `${effRel}:${f.size}`;
      if (seenBatch.has(batchKey)) {
        skippedCount += 1;
        return false;
      }
      seenBatch.add(batchKey);
      if (skipExisting) {
        const existingRelSize = existingRelMap.get(effRel);
        if (existingRelSize !== undefined && existingRelSize === f.size) {
          skippedCount += 1;
          return false;
        }
        if (!wkRel.includes('/')) {
          const existingSize = existingMap.get(f.name);
          if (existingSize !== undefined && existingSize === f.size) {
            skippedCount += 1;
            return false;
          }
        }
      }
      return true;
    });
    if (filtered.length === 0) {
      showToast('All selected files are already backed up in this folder.', 'info');
      return;
    }
    if (skippedCount > 0) {
      showToast(`Skipped ${skippedCount} duplicate file(s) already in this folder.`, 'info');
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
    setUploadJobs((prev) => {
      const activePrev = prev.filter((j) => j.status === 'uploading' || j.status === 'paused');
      const donePrev = prev.filter((j) => j.status !== 'uploading' && j.status !== 'paused').slice(0, 15);
      return [...newJobs, ...activePrev, ...donePrev];
    });
    if (fileInputRef.current) fileInputRef.current.value = '';
    if (folderInputRef.current) folderInputRef.current.value = '';

    if (vrk) {
      const createdDirs = new Set<string>();
      for (const job of newJobs) {
        const wkRel = getRelPath(job.file);
        if (!wkRel.includes('/')) continue;
        const parts = wkRel.split('/').slice(0, -1).filter(Boolean);
        let acc = currentPath;
        for (const seg of parts) {
          const nextPath = acc ? `${acc}/${seg}` : seg;
          if (!createdDirs.has(nextPath)) {
            createdDirs.add(nextPath);
            try {
              const pId = acc ? await computeBlindIndex(vrk, acc) : 'root';
              const eId = await computeBlindIndex(vrk, nextPath);
              const encMeta = await encryptMetadata(
                vrk,
                {
                  name: seg,
                  relativePath: nextPath,
                  parentPath: acc,
                  mimeCategory: 'folder',
                  size: 0,
                  modifiedAt: new Date().toISOString(),
                },
                eId
              );
              await apiFetch('/api/files/folder', {
                method: 'POST',
                body: JSON.stringify({
                  deviceId,
                  volumeKey,
                  parentId: pId,
                  entryId: eId,
                  encryptedMeta: encMeta,
                }),
              });
            } catch {
              // ignore non-fatal folder cache error
            }
          }
          acc = nextPath;
        }
      }
    }

    try {
      for (const job of newJobs) {
        await runChunkedUpload(job);
      }
    } finally {
      await flushThumbPackBatch(deviceId, volumeKey);
    }
  };

  const submitCreateFolder = async (e: React.FormEvent) => {
    e.preventDefault();
    const name = newFolderName.trim();
    if (!name || !vrk) return;
    setNewFolderOpen(false);
    const parentId = currentPath ? await computeBlindIndex(vrk, currentPath) : 'root';
    const relPath = currentPath ? `${currentPath}/${name}` : name;
    const entryId = await computeBlindIndex(vrk, relPath);
    const encryptedMeta = await encryptMetadata(
      vrk,
      {
        name,
        relativePath: relPath,
        parentPath: currentPath,
        mimeCategory: 'folder',
        size: 0,
        modifiedAt: new Date().toISOString(),
      },
      entryId
    );
    await apiFetch('/api/files/folder', {
      method: 'POST',
      body: JSON.stringify({ deviceId, volumeKey, parentId, entryId, encryptedMeta }),
    });
    showToast(`Created encrypted folder "${name}"`, 'ok');
    loadFiles();
  };

  const submitRename = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!renameTarget || !vrk) return;
    const newName = renameValue.trim();
    const target = renameTarget;
    setRenameTarget(null);
    if (!newName || newName === target.name || !target.entryId) return;
    const parentPath = target.relativePath.includes('/')
      ? target.relativePath.slice(0, target.relativePath.lastIndexOf('/'))
      : '';
    const newRel = parentPath ? `${parentPath}/${newName}` : newName;
    const encryptedMeta = await encryptMetadata(
      vrk,
      {
        name: newName,
        relativePath: newRel,
        parentPath,
        mimeCategory: target.isDir ? 'folder' : inferCategory(newName),
        size: target.size,
        modifiedAt: new Date().toISOString(),
      },
      target.entryId!
    );
    await apiFetch('/api/files/rename', {
      method: 'POST',
      body: JSON.stringify({ deviceId, volumeKey, entryId: target.entryId, encryptedMeta }),
    });
    showToast(`Renamed to "${newName}"`, 'ok');
    loadFiles();
  };

  const submitMove = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!moveTarget || !vrk || !moveTarget.entryId) return;
    const target = moveTarget;
    const dstDir = moveValue.trim().replace(/^\/+|\/+$/g, '');
    setMoveTarget(null);
    const targetParentId = dstDir ? await computeBlindIndex(vrk, dstDir) : 'root';
    const newRel = dstDir ? `${dstDir}/${target.name}` : target.name;
    const encryptedMeta = await encryptMetadata(
      vrk,
      {
        name: target.name,
        relativePath: newRel,
        parentPath: dstDir,
        mimeCategory: target.mimeCategory,
        size: target.size,
        modifiedAt: new Date().toISOString(),
      },
      target.entryId!
    );
    await apiFetch('/api/files/move', {
      method: 'POST',
      body: JSON.stringify({ deviceId, volumeKey, entryId: target.entryId, targetParentId, encryptedMeta }),
    });
    showToast(`Moved "${target.name}"`, 'ok');
    loadFiles();
  };

  const confirmDelete = async () => {
    if (!deleteTargets || deleteTargets.length === 0) return;
    const paths = deleteTargets;
    setDeleteTargets(null);
    const pathSet = new Set(paths);
    const targets = entries.filter((e) => pathSet.has(e.relativePath));
    if (targets.length === 0) return;

    // Optimistic removal so UI responds instantaneously on 1,000+ selections
    setEntries((prev) => prev.filter((e) => !pathSet.has(e.relativePath)));
    setSelected(new Set());

    try {
      const CHUNK_SZ = 1000;
      for (let i = 0; i < targets.length; i += CHUNK_SZ) {
        const chunk = targets.slice(i, i + CHUNK_SZ);
        await apiFetch('/api/files/delete-batch', {
          method: 'POST',
          body: JSON.stringify({
            deviceId,
            volumeKey,
            items: chunk.map((t) =>
              t.entryId ? { entryId: t.entryId } : { path: t.relativePath }
            ),
          }),
        });
      }
      await Promise.allSettled(
        targets.map((t) => evictCachedThumbnail(deviceId, volumeKey, t.entryId || t.relativePath))
      );
      showToast(`Deleted ${targets.length} item(s)`, 'info');
    } catch (err) {
      showToast(err instanceof Error ? err.message : 'Batch delete failed', 'danger');
    }
    loadFiles();
  };

  const submitShare = async (e: React.FormEvent) => {
    e.preventDefault();
    const targets = shareTargets;
    const customPass = sharePasscode.trim();
    setShareTargets(null);
    setSharePasscode('');
    if (!targets || targets.length === 0 || !vrk) return;

    const links: string[] = [];
    for (const f of targets) {
      if (!f.entryId || !f.wrappedFek || !f.streamHeader) continue;
      const keyVer = f.keyVersion || 1;
      const fek = await unwrapEntryFek(f);
      const zk = await createZeroKnowledgeShare(
        fek,
        { name: f.name, mimeCategory: f.mimeCategory, size: f.size },
        f.streamHeader,
        f.entryId,
        keyVer,
        customPass || undefined
      );
      zeroizeBytes(fek);
      const res = await apiFetch<{ token: string }>('/api/files/share', {
        method: 'POST',
        body: JSON.stringify({
          deviceId,
          volumeKey,
          fileId: f.entryId,
          wrappedShareFek: zk.wrappedShareFek,
          encryptedShareMeta: zk.encryptedShareMeta,
          kdfSalt: zk.kdfSalt,
          authVerifier: zk.authVerifier,
          expiresInHours: 24,
        }),
      });
      const frag = zk.shareSecretB64 ? `#k=${zk.shareSecretB64}` : '';
      const url = `${window.location.origin}/#/share/${res.token}${frag}`;
      links.push(
        `Cloudora Zero-Knowledge Share\nFile: ${f.name}\nLink: ${url}${customPass ? `\nPasscode: ${customPass}` : ''}`
      );
    }
    const text = links.join('\n\n');
    if (navigator.share) {
      try {
        await navigator.share({ title: targets.length === 1 ? targets[0].name : `${targets.length} Cloudora E2EE files`, text });
        return;
      } catch {
        // fallback to clipboard
      }
    }
    await navigator.clipboard.writeText(text);
    showToast(`Zero-knowledge share link${targets.length > 1 ? 's' : ''} copied to clipboard`, 'ok');
  };

  const fetchAndDecryptV2Entry = useCallback(
    async (
      entry: FileEntry,
      quality: 'standard' | 'original' = 'standard',
      mode: '' | 'continue' = ''
    ): Promise<{ blob: Blob; isPartialPreview: boolean }> => {
      if (!vrk || !entry.entryId) {
        throw new Error('Vault locked or missing E2EE entry ID');
      }
      const mime = isVideoPreview(entry) ? inferVideoMime(entry.name) : 'application/octet-stream';

      // Always fetch directly from Cloud (Google Drive / S3 LRU) if present — do not touch Agent device
      const cloudPlan = await apiFetch<{
        mode: string;
        downloadUrl?: string;
        accessToken?: string;
        canStageToDrive?: boolean;
        encryptionVersion?: string;
        wrappedFek?: string;
        keyVersion?: number;
        vaultKeyVersion?: number;
        keyWrapNonce?: string;
        vaultId?: string;
        frameSize?: number;
        streamHeader?: string;
      }>('/api/transfers/resolve-source', {
        method: 'POST',
        body: JSON.stringify({ deviceId, volumeKey, fileId: entry.entryId }),
      }).catch(() => null);

      let directCloudCipher: Uint8Array | null = null;
      let vidCloudMissing = false;
      if (cloudPlan?.mode === 'gdrive_direct' && cloudPlan.downloadUrl && cloudPlan.accessToken) {
        directCloudCipher = await downloadFromDriveDirect(cloudPlan.downloadUrl, cloudPlan.accessToken).catch((err: any) => {
          const msg = String(err?.message || '');
          vidCloudMissing = msg.includes('(404)') || msg.includes('(410)');
          return null;
        });
      } else if (cloudPlan?.mode === 's3_direct' && cloudPlan.downloadUrl) {
        const s3Resp = await fetch(cloudPlan.downloadUrl).catch(() => null);
        if (s3Resp && s3Resp.ok) {
          directCloudCipher = new Uint8Array(await s3Resp.arrayBuffer());
        } else if (s3Resp && (s3Resp.status === 404 || s3Resp.status === 410)) {
          vidCloudMissing = true;
        }
      } else if (cloudPlan?.mode === 'agent_online' && cloudPlan.canStageToDrive) {
        const ready = await triggerOnDemandDrivePull(deviceId, volumeKey, entry.entryId).catch(() => null);
        if (ready) {
          directCloudCipher = await downloadFromDriveDirect(ready.downloadUrl, ready.accessToken).catch(() => null);
        }
      }
      if (!directCloudCipher && vidCloudMissing) {
        const restagePlan = await apiFetch<typeof cloudPlan>('/api/transfers/resolve-source', {
          method: 'POST',
          body: JSON.stringify({ deviceId, volumeKey, fileId: entry.entryId, skipCloudCache: true }),
        }).catch(() => null);
        if (restagePlan?.mode === 'agent_online' && restagePlan.canStageToDrive) {
          const ready = await triggerOnDemandDrivePull(deviceId, volumeKey, entry.entryId, 0, 0, true).catch(() => null);
          if (ready) {
            directCloudCipher = await downloadFromDriveDirect(ready.downloadUrl, ready.accessToken).catch(() => null);
          }
        }
      }
      if (directCloudCipher) {
        const effWrappedFek = cloudPlan?.wrappedFek || entry.wrappedFek;
        if (!effWrappedFek) throw new Error('Missing wrapped FEK for e2ee video');
        const keyVer = cloudPlan?.keyVersion || entry.keyVersion || 1;
        const effEncVer = cloudPlan?.encryptionVersion || entry.encryptionVersion || E2EE_VERSION_V2;
        const fek = await unwrapEntryFek(entry, effWrappedFek, keyVer, {
          vaultId: cloudPlan?.vaultId,
          keyWrapNonce: cloudPlan?.keyWrapNonce,
          vaultKeyVersion: cloudPlan?.vaultKeyVersion,
          encryptionVersion: effEncVer,
        });
        const parts: BlobPart[] = [];
        try {
          if (effEncVer === E2EE_VERSION_V3 && (cloudPlan?.streamHeader || entry.streamHeader)) {
            const framePlain = cloudPlan?.frameSize || entry.frameSize || PLAIN_CHUNK_SIZE;
            const stream = await createDecryptStream(fek, cloudPlan?.streamHeader || entry.streamHeader || '', entry.entryId, keyVer);
            const maxC = framePlain + SECRETSTREAM_ABYTES;
            for (let off = 0, idx = 0; off < directCloudCipher.length; off += maxC, idx++) {
              const { plaintext } = stream.decryptChunk(directCloudCipher.subarray(off, Math.min(directCloudCipher.length, off + maxC)), idx);
              parts.push(new Uint8Array(plaintext));
            }
          } else {
            const v2Max = (cloudPlan?.frameSize || entry.frameSize || V2_PLAIN_CHUNK_SIZE) + V2_OVERHEAD_BYTES;
            for (let off = 0, idx = 0; off < directCloudCipher.length; off += v2Max, idx++) {
              const pt = await decryptV2Chunk(fek, entry.entryId, keyVer, idx, directCloudCipher.subarray(off, Math.min(directCloudCipher.length, off + v2Max)));
              parts.push(new Uint8Array(pt));
            }
          }
          return { blob: new Blob(parts, { type: mime }), isPartialPreview: false };
        } finally {
          zeroizeBytes(fek);
        }
      }

      const planQs = new URLSearchParams({
        deviceId,
        volumeKey,
        fileId: entry.entryId,
        quality,
        ...(mode ? { mode } : {}),
      });
      const planResp = await fetch(`/api/transfers/video-cache/stream-plan?${planQs.toString()}`, {
        credentials: 'include',
      });

      // Fallback to direct Agent download whenever B2 stream-plan is unavailable (404/503/507/403/etc.)
      if (!planResp.ok) {
        const errJson = await planResp.json().catch(() => ({}));
        if (planResp.status !== 401) {
          if (!entry.wrappedFek) throw new Error('Missing wrapped FEK for e2ee-v2 file');
          const dlQs = new URLSearchParams({ deviceId, volumeKey, fileId: entry.entryId });
          const dlResp = await fetch(`/api/transfers/download?${dlQs.toString()}`, { credentials: 'include' });
          if (!dlResp.ok) {
            const d = await dlResp.json().catch(() => ({}));
            throw new Error(d.error || `Download failed (${dlResp.status})`);
          }
          const cipherBytes = new Uint8Array(await dlResp.arrayBuffer());
          const keyVer = entry.keyVersion || 1;
          const fek = await unwrapEntryFek(entry);
          const parts: BlobPart[] = [];
          try {
            let off = 0;
            let idx = 0;
            while (off < cipherBytes.length) {
              const end = Math.min(cipherBytes.length, off + V2_CIPHER_CHUNK_SIZE);
              const pt = await decryptV2Chunk(fek, entry.entryId, keyVer, idx, cipherBytes.subarray(off, end));
              parts.push(new Uint8Array(pt));
              off = end;
              idx += 1;
            }
            return { blob: new Blob(parts, { type: mime }), isPartialPreview: false };
          } finally {
            zeroizeBytes(fek);
          }
        }
        throw new Error(errJson.error || `Stream plan failed (${planResp.status})`);
      }

      const plan = (await planResp.json()) as {
        encryptionVersion?: string;
        keyVersion?: number;
        vaultKeyVersion?: number;
        vaultId?: string;
        keyWrapNonce?: string;
        wrappedFek: string;
        totalChunks: number;
        mode?: string;
        cacheOnly?: boolean;
        isPreview?: boolean;
        isPartialPreview?: boolean;
        headTailUrl?: string;
        headAccessToken?: string;
        headTailAccessToken?: string;
        stageUrl?: string;
        stageStartChunk?: number;
        stageEndChunk?: number;
        stageStatus?: string;
      };

      const keyVer = plan.keyVersion || entry.keyVersion || 1;
      const fek = await unwrapEntryFek(entry, plan.wrappedFek, keyVer, {
        vaultId: plan.vaultId,
        keyWrapNonce: plan.keyWrapNonce,
        vaultKeyVersion: plan.vaultKeyVersion,
        encryptionVersion: plan.encryptionVersion,
      });
      const isPreview = Boolean(plan.isPreview);
      const isPartialPreview = Boolean(plan.isPartialPreview);
      const cacheOnly = Boolean(plan.cacheOnly || plan.mode === 'preview_only');
      const htFileId = isPreview ? `prev_${entry.entryId}` : entry.entryId;

      const directAgentDownload = async (): Promise<{ blob: Blob; isPartialPreview: boolean }> => {
        const entryId = entry.entryId || '';
        if (!entry.wrappedFek || !entryId) throw new Error('Missing wrapped FEK for e2ee-v2 file');
        const dlQs = new URLSearchParams({ deviceId, volumeKey, fileId: entryId });
        const dlResp = await fetch(`/api/transfers/download?${dlQs.toString()}`, { credentials: 'include' });
        if (!dlResp.ok) {
          const d = await dlResp.json().catch(() => ({}));
          throw new Error(d.error || `Download failed (${dlResp.status})`);
        }
        const cipherBytes = new Uint8Array(await dlResp.arrayBuffer());
        const parts: BlobPart[] = [];
        let off = 0;
        let idx = 0;
        while (off < cipherBytes.length) {
          const end = Math.min(cipherBytes.length, off + V2_CIPHER_CHUNK_SIZE);
          const pt = await decryptV2Chunk(fek, entryId, keyVer, idx, cipherBytes.subarray(off, end));
          parts.push(new Uint8Array(pt));
          off = end;
          idx += 1;
        }
        return { blob: new Blob(parts, { type: mime }), isPartialPreview: false };
      };

      if (!plan.headTailUrl && plan.stageStatus === 'agent_offline') {
        try {
          return await directAgentDownload();
        } catch {
          throw new Error('Archived on your Redmi Agent, which is offline (503)');
        }
      }

      const chunkMap = new Map<number, Uint8Array>();

      if (plan.headTailUrl) {
        const htToken = plan.headAccessToken || plan.headTailAccessToken;
        const htBuf = htToken
          ? await downloadFromDriveDirect(plan.headTailUrl, htToken).catch(() => null)
          : await fetch(plan.headTailUrl).then(async (r) => (r.ok ? new Uint8Array(await r.arrayBuffer()) : null)).catch(() => null);
        if (!htBuf) {
          return directAgentDownload();
        }
        const encodedMap = decodeHeadTailBundle(htBuf);
        for (const [idx, ct] of encodedMap.entries()) {
          const pt = await decryptV2Chunk(fek, htFileId, keyVer, idx, ct);
          chunkMap.set(idx, pt);
        }
      }

      if (!cacheOnly && plan.stageStatus === 'direct_agent_fallback') {
        return directAgentDownload();
      }

      if (!cacheOnly && (plan.stageStatus === 'staging' || plan.stageStatus === 'ready') && plan.stageUrl) {
        const startChunk = Math.max(0, plan.stageStartChunk ?? 0);
        const endChunk = plan.stageEndChunk ?? Math.max(0, plan.totalChunks - 1);
        let stageBytes: Uint8Array | null = null;
        for (let attempt = 0; attempt < 45; attempt += 1) {
          const stResp = await fetch(plan.stageUrl);
          if (stResp.ok) {
            stageBytes = new Uint8Array(await stResp.arrayBuffer());
            break;
          }
          if (stResp.status !== 404 && stResp.status !== 403) {
            throw new Error(`Stage fetch failed (${stResp.status})`);
          }
          await new Promise((r) => setTimeout(r, 1500));
        }
        if (!stageBytes) {
          throw new Error('Timed out waiting for Redmi Agent to stage video to B2');
        }
        let off = 0;
        let idx = startChunk;
        while (off < stageBytes.length && idx <= endChunk) {
          const end = Math.min(stageBytes.length, off + V2_CIPHER_CHUNK_SIZE);
          const pt = await decryptV2Chunk(fek, entry.entryId, keyVer, idx, stageBytes.subarray(off, end));
          chunkMap.set(idx, pt);
          off = end;
          idx += 1;
        }
        if (plan.stageStatus === 'staging') {
          fetch('/api/transfers/video-cache/stage-done', {
            method: 'POST',
            credentials: 'include',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ deviceId, volumeKey, fileId: entry.entryId }),
          }).catch(() => {});
        }
      }

      const orderedIndices = Array.from(chunkMap.keys()).sort((a, b) => a - b);
      if (orderedIndices.length === 0) {
        throw new Error('No playable video chunks returned');
      }
      const plainParts: BlobPart[] = orderedIndices.map((idx) => new Uint8Array(chunkMap.get(idx)!));
      return { blob: new Blob(plainParts, { type: mime }), isPartialPreview };
    },
    [deviceId, volumeKey, vrk]
  );

  const fetchAndDecryptEntry = useCallback(
    async (
      entry: FileEntry,
      quality: 'standard' | 'original' = 'standard',
      mode: '' | 'continue' = ''
    ): Promise<{ blob: Blob; isPartialPreview: boolean }> => {
      // Explicit read-only support for pre-E2EE legacy files on disk
      if (entry.encryptionVersion !== 'e2ee-v1' && entry.encryptionVersion !== 'e2ee-v2' && entry.encryptionVersion !== 'e2ee-v3') {
        const qs = new URLSearchParams({
          deviceId,
          volumeKey,
          path: entry.relativePath,
        });
        const resp = await fetch(`/api/transfers/download?${qs.toString()}`, { credentials: 'include' });
        if (!resp.ok) {
          const d = await resp.json().catch(() => ({}));
          throw new Error(d.error || `Download failed (${resp.status})`);
        }
        return { blob: await resp.blob(), isPartialPreview: false };
      }
      const isSeekableVideo =
        entry.encryptionVersion === 'e2ee-v2' ||
        (entry.encryptionVersion === 'e2ee-v3' && !entry.streamHeader);
      if (isSeekableVideo && isVideoPreview(entry)) {
        return fetchAndDecryptV2Entry(entry, quality, mode);
      }
      if (!entry.entryId || !entry.wrappedFek || ((entry.encryptionVersion === 'e2ee-v1' || (entry.encryptionVersion === 'e2ee-v3' && !entry.vaultId)) && !entry.streamHeader)) {
        throw new Error('Vault locked or missing E2EE key envelope');
      }
      const blobCacheKey = `${deviceId}:${volumeKey}:${entry.entryId}:${entry.integrityHash || entry.modifiedAt || ''}`;
      let cipherBytes = await getCachedEncryptedFile(blobCacheKey);
      let resolvedServerE2ee = '';
      let resolvedFrameSize = 0;
      let resolvedStreamHeader = '';
      let resolvedIntegrityHash = '';

      if (!cipherBytes) {
        const plan = await apiFetch<{
          mode: string;
          downloadUrl?: string;
          accessToken?: string;
          canStageToDrive?: boolean;
        }>('/api/transfers/resolve-source', {
          method: 'POST',
          body: JSON.stringify({ deviceId, volumeKey, fileId: entry.entryId }),
        }).catch(() => null);

        let dlCloudMissing = false;
        if (plan?.mode === 'gdrive_direct' && plan.downloadUrl && plan.accessToken) {
          cipherBytes = await downloadFromDriveDirect(plan.downloadUrl, plan.accessToken).catch((err: any) => {
            const msg = String(err?.message || '');
            dlCloudMissing = msg.includes('(404)') || msg.includes('(410)');
            return null;
          });
        } else if (plan?.mode === 's3_direct' && plan.downloadUrl) {
          const s3Resp = await fetch(plan.downloadUrl).catch(() => null);
          if (s3Resp?.ok) {
            cipherBytes = new Uint8Array(await s3Resp.arrayBuffer());
          } else if (s3Resp && (s3Resp.status === 404 || s3Resp.status === 410)) {
            dlCloudMissing = true;
          }
        } else if (plan?.mode === 'agent_online' && plan.canStageToDrive) {
          try {
            showToast(`Pulling ${entry.name} via Google Drive (0 Render bandwidth)...`, 'info');
            const ready = await triggerOnDemandDrivePull(deviceId, volumeKey, entry.entryId);
            cipherBytes = await downloadFromDriveDirect(ready.downloadUrl, ready.accessToken);
          } catch {
            // Fallback seamlessly to standard online stream if on-demand Drive staging fails
          }
        }

        if (!cipherBytes && dlCloudMissing) {
          const restagePlan = await apiFetch<typeof plan>('/api/transfers/resolve-source', {
            method: 'POST',
            body: JSON.stringify({ deviceId, volumeKey, fileId: entry.entryId, skipCloudCache: true }),
          }).catch(() => null);
          if (restagePlan?.mode === 'agent_online' && restagePlan.canStageToDrive) {
            try {
              showToast(`Cloud copy deleted — re-uploading ${entry.name} from Agent...`, 'info');
              const ready = await triggerOnDemandDrivePull(deviceId, volumeKey, entry.entryId, 0, 0, true);
              cipherBytes = await downloadFromDriveDirect(ready.downloadUrl, ready.accessToken);
            } catch {
              // Fall through to standard relay
            }
          }
        }

        if (!cipherBytes) {
          const qs = new URLSearchParams({
            deviceId,
            volumeKey,
            fileId: entry.entryId,
          });
          const resp = await fetch(`/api/transfers/download?${qs.toString()}`, { credentials: 'include' });
          if (!resp.ok) {
            const d = await resp.json().catch(() => ({}));
            throw new Error(d.error || `Download failed (${resp.status})`);
          }
          resolvedServerE2ee = resp.headers.get('X-Cloudora-E2EE') || '';
          resolvedFrameSize = Number(resp.headers.get('X-Cloudora-Frame-Size') || 0);
          resolvedStreamHeader = resp.headers.get('X-Cloudora-Stream-Header') || '';
          resolvedIntegrityHash = resp.headers.get('X-Cloudora-Integrity-Hash') || '';
          cipherBytes = new Uint8Array(await resp.arrayBuffer());
        }

        await putCachedEncryptedFile(blobCacheKey, cipherBytes);
      }

      const keyVer = entry.keyVersion || 1;
      const fek = await unwrapEntryFek(entry);
      const serverE2ee = resolvedServerE2ee;
      const plainParts: BlobPart[] = [];

      try {
        const useV2Decrypt =
          serverE2ee === 'e2ee-v2' ||
          ((serverE2ee === 'e2ee-v3' || (!serverE2ee && entry.encryptionVersion === 'e2ee-v3')) && !(entry.streamHeader || resolvedStreamHeader)) ||
          (entry.encryptionVersion === 'e2ee-v2' && serverE2ee !== 'e2ee-v3');
        if (useV2Decrypt) {
          const v2ChunkMax = V2_PLAIN_CHUNK_SIZE + V2_OVERHEAD_BYTES;
          let offset = 0;
          let chunkIndex = 0;
          while (offset < cipherBytes.length) {
            const end = Math.min(cipherBytes.length, offset + v2ChunkMax);
            const pt = await decryptV2Chunk(fek, entry.entryId, keyVer, chunkIndex, cipherBytes.subarray(offset, end));
            plainParts.push(new Uint8Array(pt));
            offset = end;
            chunkIndex += 1;
          }
        } else {
          const framePlainSize = entry.frameSize || resolvedFrameSize || PLAIN_CHUNK_SIZE;
          const stream = await createDecryptStream(fek, entry.streamHeader || resolvedStreamHeader || '', entry.entryId, keyVer);
          const cipherChunkMax = framePlainSize + SECRETSTREAM_ABYTES;
          let offset = 0;
          let chunkIndex = 0;
          while (offset < cipherBytes.length) {
            const end = Math.min(cipherBytes.length, offset + cipherChunkMax);
            const slice = cipherBytes.subarray(offset, end);
            const { plaintext } = stream.decryptChunk(slice, chunkIndex);
            plainParts.push(new Uint8Array(plaintext));
            offset = end;
            chunkIndex += 1;
          }
          if (!stream.isFinalized()) {
            throw new Error('Ciphertext truncated: missing authenticated TAG_FINAL');
          }
        }
        const mime =
          entry.mimeCategory === 'image'
            ? 'image/*'
            : entry.mimeCategory === 'video'
            ? inferVideoMime(entry.name)
            : entry.mimeCategory === 'pdf'
            ? 'application/pdf'
            : 'application/octet-stream';
        const outBlob = new Blob(plainParts, { type: mime });
        const expectedHash = entry.integrityHash || resolvedIntegrityHash || '';
        if (expectedHash) {
          const hashBuf = await crypto.subtle.digest('SHA-256', await outBlob.arrayBuffer());
          const actualHash = Array.from(new Uint8Array(hashBuf))
            .map((b) => b.toString(16).padStart(2, '0'))
            .join('');
          if (actualHash !== expectedHash.toLowerCase()) {
            throw new Error('Plaintext SHA-256 integrity verification failed');
          }
        }
        return { blob: outBlob, isPartialPreview: false };
      } finally {
        zeroizeBytes(fek);
      }
    },
    [deviceId, fetchAndDecryptV2Entry, unwrapEntryFek, volumeKey]
  );

  const performDownloadEntry = useCallback(
    async (entry: FileEntry, quality: 'standard' | 'original' = 'original') => {
      const isSeekableV = entry.encryptionVersion === 'e2ee-v2' || (entry.encryptionVersion === 'e2ee-v3' && !entry.streamHeader);
      try {
        showToast(
          quality === 'standard' && isSeekableV
            ? `Downloading Standard 360p ${entry.name}...`
            : `Decrypting ${entry.name}...`,
          'info'
        );
        const { blob } = await fetchAndDecryptEntry(entry, quality);
        const url = URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = entry.name;
        document.body.appendChild(a);
        a.click();
        document.body.removeChild(a);
        setTimeout(() => URL.revokeObjectURL(url), 10000);
      } catch (err) {
        showToast(err instanceof Error ? err.message : 'Decryption failed', 'danger');
      }
    },
    [fetchAndDecryptEntry, showToast]
  );

  const handleDownloadEntry = useCallback(
    async (entry: FileEntry) => {
      const isSeekableV = entry.encryptionVersion === 'e2ee-v2' || (entry.encryptionVersion === 'e2ee-v3' && !entry.streamHeader);
      if (isVideoPreview(entry) && isSeekableV) {
        setDownloadQualityTarget(entry);
        return;
      }
      await performDownloadEntry(entry, 'original');
    },
    [performDownloadEntry]
  );

  const downloadUrl = useCallback(
    (entry: FileEntry, preview = false) => {
      const qs = new URLSearchParams({
        deviceId,
        volumeKey,
        fileId: entry.entryId || entry.relativePath,
        ...(preview ? { preview: '1' } : {}),
      });
      return `/api/transfers/download?${qs.toString()}`;
    },
    [deviceId, volumeKey]
  );

  const selectedEntries = useMemo(
    () => entries.filter((e) => selected.has(e.relativePath)),
    [entries, selected]
  );
  const selectedFiles = useMemo(
    () => selectedEntries.filter((e) => !e.isDir),
    [selectedEntries]
  );

  const handleBulkDownload = async () => {
    for (let i = 0; i < selectedFiles.length; i += 1) {
      await handleDownloadEntry(selectedFiles[i]);
      if (i < selectedFiles.length - 1) {
        await new Promise((r) => setTimeout(r, 400));
      }
    }
  };

  const closePreview = useCallback(() => {
    previewLoadSeqRef.current += 1;
    previewStreamDestroyRef.current?.();
    previewStreamDestroyRef.current = null;
    setPreviewEntry(null);
    setPreviewBlobUrl((current) => {
      if (current?.startsWith('blob:')) URL.revokeObjectURL(current);
      return null;
    });
  }, []);

  useEffect(
    () => () => {
      previewLoadSeqRef.current += 1;
      previewStreamDestroyRef.current?.();
      previewStreamDestroyRef.current = null;
    },
    []
  );

  const toggleSelectAll = useCallback(() => {
    setSelected((prev) => {
      if (prev.size === entries.length && entries.length > 0) return new Set();
      return new Set(entries.map((e) => e.relativePath));
    });
  }, [entries]);

  const handleToggleSelect = useCallback((path: string, checked: boolean) => {
    setSelected((prev) => {
      const next = new Set(prev);
      if (checked) next.add(path);
      else next.delete(path);
      return next;
    });
  }, []);

  const openPreview = useCallback(
    async (entry: FileEntry, quality: 'standard' | 'original' = 'standard', mode: '' | 'continue' = '', seekSec = 0) => {
      const loadSeq = ++previewLoadSeqRef.current;
      previewStreamDestroyRef.current?.();
      previewStreamDestroyRef.current = null;
      if (previewBlobUrl) {
        if (previewBlobUrl.startsWith('blob:')) URL.revokeObjectURL(previewBlobUrl);
        setPreviewBlobUrl(null);
      }
      setPreviewEntry(entry);
      setPreviewIsPartial(false);
      setPreviewSeekSec(seekSec);
      setPreviewText('');
      setPreviewSheets([]);
      setActiveSheetIdx(0);
      setSheetError('');
      try {
        const streamEntry = {
          ...entry,
          deviceId: entry.deviceId || deviceId,
          volumeKey: entry.volumeKey || volumeKey,
        };
        if (isVideoPreview(entry) && vrk) {
          const canProgressiveStream = await canStreamVideoProgressive(streamEntry, quality);
          if (loadSeq !== previewLoadSeqRef.current) return;
          if (canProgressiveStream) {
            const stream = await createProgressiveVideoStream(streamEntry, vrk, fullVault, quality);
            if (loadSeq !== previewLoadSeqRef.current) {
              stream.destroy();
              return;
            }
            previewStreamDestroyRef.current = stream.destroy;
            setPreviewBlobUrl(stream.streamUrl);
            return;
          }
        }

        if (loadSeq !== previewLoadSeqRef.current) return;
        let decryptedRes: { blob: Blob; isPartialPreview: boolean };
        try {
          decryptedRes = await fetchAndDecryptEntry(entry, quality, mode);
        } catch (primaryErr) {
          if (!vrk || !entry.entryId || !entry.encryptionVersion || entry.encryptionVersion === 'legacy') {
            throw primaryErr;
          }
          const { decryptEntryForViewer } = await import('../utils/mediaDecrypt');
          decryptedRes = await decryptEntryForViewer(
            { ...entry, deviceId: entry.deviceId || deviceId, volumeKey: entry.volumeKey || volumeKey },
            vrk,
            fullVault,
            { quality, mode }
          );
        }
        if (loadSeq !== previewLoadSeqRef.current) return;
        const { blob, isPartialPreview } = decryptedRes;
        setPreviewIsPartial(isPartialPreview);
        if (isSpreadsheetEntry(entry)) {
          setSheetLoading(true);
          try {
            const buf = await blob.arrayBuffer();
            const XLSX = await import('xlsx');
            const wb = XLSX.read(buf, { type: 'array' });
            const parsed = wb.SheetNames.map((name) => {
              const ws = wb.Sheets[name];
              const rawRows = XLSX.utils.sheet_to_json<unknown[]>(ws, { header: 1, defval: '' });
              const rows = rawRows.slice(0, 500).map((r) =>
                (Array.isArray(r) ? r : []).slice(0, 50).map((cell) => String(cell ?? ''))
              );
              return { name, rows };
            });
            setPreviewSheets(parsed);
          } finally {
            setSheetLoading(false);
          }
        } else if (isTextLikeEntry(entry)) {
          const txt = await blob.text();
          setPreviewText(txt.slice(0, 80000));
        } else {
          setPreviewBlobUrl(URL.createObjectURL(blob));
        }
      } catch (err) {
        if (loadSeq === previewLoadSeqRef.current) {
          setSheetError(err instanceof Error ? err.message : 'Unable to decrypt preview');
        }
      }
    },
    [fetchAndDecryptEntry, previewBlobUrl, vrk, deviceId, volumeKey, fullVault]
  );

  const handleOpenEntry = useCallback(
    (entry: FileEntry) => {
      if (entry.isDir) {
        setCurrentPath(entry.relativePath);
      } else {
        openPreview(entry);
      }
    },
    [openPreview]
  );

  const handleShareEntry = useCallback((entry: FileEntry) => {
    setSharePasscode('');
    setShareTargets([entry]);
  }, []);

  const handlePinToFilebase = useCallback(async (files: FileEntry[]) => {
    if (!files.length || !deviceId) return;
    try {
      const items = files.map((f) => ({
        deviceId,
        volumeKey: f.volumeKey || volumeKey || 'internal',
        fileId: f.entryId || f.relativePath,
        name: f.name,
        size: f.size || 0,
      }));
      await apiFetch('/api/delivery/filebase/pin', {
        method: 'POST',
        body: JSON.stringify({ items, pinned: true }),
      });

      let synced = 0;
      for (const item of items) {
        try {
          const dlResp = await fetch(
            `/api/transfers/download?deviceId=${encodeURIComponent(item.deviceId)}&volumeKey=${encodeURIComponent(item.volumeKey)}&fileId=${encodeURIComponent(item.fileId)}`,
            { credentials: 'include' }
          );
          if (!dlResp.ok) continue;
          const cipherBuf = await dlResp.arrayBuffer();
          const cipherBlob = new Blob([cipherBuf], { type: 'text/plain' });
          const initRes = await apiFetch<{ objectKey: string; uploadUrl: string }>('/api/delivery/filebase/cache-init', {
            method: 'POST',
            body: JSON.stringify({
              deviceId: item.deviceId,
              volumeKey: item.volumeKey,
              fileId: item.fileId,
              encryptedSize: cipherBlob.size,
            }),
          });
          let putOk = false;
          try {
            const up = await fetch(initRes.uploadUrl, {
              method: 'PUT',
              headers: { 'Content-Type': 'text/plain' },
              body: cipherBlob,
            });
            putOk = up.ok;
          } catch {
            putOk = false;
          }
          if (!putOk) {
            const proxyUp = await fetch(
              `/api/delivery/filebase/proxy-upload?objectKey=${encodeURIComponent(initRes.objectKey)}`,
              {
                method: 'PUT',
                credentials: 'include',
                headers: { 'Content-Type': 'text/plain' },
                body: cipherBlob,
              }
            );
            putOk = proxyUp.ok;
          }
          if (putOk) {
            await apiFetch('/api/delivery/filebase/cache-complete', {
              method: 'POST',
              body: JSON.stringify({
                deviceId: item.deviceId,
                volumeKey: item.volumeKey,
                fileId: item.fileId,
                objectKey: initRes.objectKey,
                encryptedSize: cipherBlob.size,
              }),
            });
            synced += 1;
          }
        } catch {
          // Leave as Pending Agent Sync if unreachable right now
        }
      }

      if (synced === items.length) {
        showToast(`Uploaded ${synced} file(s) to Filebase LRU cache`, 'ok');
      } else if (synced > 0) {
        showToast(`Uploaded ${synced} to Filebase; ${items.length - synced} queued for Agent reconnect`, 'ok');
      } else {
        showToast(`Marked ${items.length} file(s) for Filebase (will sync when Agent reconnects)`, 'ok');
      }
    } catch (err: any) {
      showToast(err?.message || 'Failed to pin files to Filebase', 'danger');
    }
  }, [deviceId, volumeKey, showToast]);

  const handleSaveToCloudLru = useCallback(async (files: FileEntry[]) => {
    const cacheable = files.filter((f) => Boolean(f.entryId) && !f.isDir);
    if (!cacheable.length || !deviceId) return;
    try {
      const res = await apiFetch<{
        ok: boolean;
        results: Array<{ entryId: string; status: string; provider?: string }>;
      }>('/api/files/save-cloud-lru', {
        method: 'POST',
        body: JSON.stringify({
          deviceId,
          volumeKey,
          items: cacheable.map((f) => ({
            entryId: f.entryId!,
            volumeKey: f.volumeKey || volumeKey || 'internal',
          })),
        }),
      });
      const firstProv = res.results?.find((r) => r.provider)?.provider || 'Cloud LRU';
      const synced = res.results?.filter((r) => ['already_in_cloud', 'stored_in_cloud'].includes(r.status)).length || 0;
      const syncing = res.results?.filter((r) => r.status === 'syncing_to_cloud').length || 0;
      const queued = res.results?.filter((r) => r.status === 'queued_for_agent').length || 0;
      if (syncing > 0) {
        showToast(`Syncing ${syncing} file(s) to ${firstProv} Cloud LRU (0 Render bytes)`, 'ok');
      } else if (synced > 0 && queued === 0) {
        showToast(`Saved ${synced} file(s) to ${firstProv} Cloud LRU`, 'ok');
      } else {
        showToast(`Queued ${queued || cacheable.length} file(s) for ${firstProv} Cloud LRU on Agent reconnect`, 'info');
      }
      loadFiles(true);
    } catch (err: any) {
      showToast(err?.message || 'Save to Cloud LRU failed', 'danger');
    }
  }, [deviceId, volumeKey, showToast, loadFiles]);

  const handleBulkPinImportant = useCallback(async (files: FileEntry[]) => {
    const pinnable = files.filter((f) => Boolean(f.entryId));
    if (!pinnable.length || !deviceId) return;
    const wantPin = pinnable.some((f) => !f.pinnedImportant);
    try {
      let okCount = 0;
      let lastStatus = '';
      let lastProvider = '';
      for (const f of pinnable) {
        const res = await apiFetch<{
          needsAgentSync?: boolean;
          status?: string;
          provider?: string | null;
        }>(
          `/api/files/${encodeURIComponent(f.entryId!)}/pin`,
          {
            method: 'PATCH',
            body: JSON.stringify({ deviceId, volumeKey: f.volumeKey || volumeKey, pinnedImportant: wantPin }),
          }
        );
        okCount += 1;
        lastStatus = res.status || '';
        lastProvider = res.provider || lastProvider;
      }
      showToast(
        wantPin
          ? lastStatus === 'syncing_to_cloud'
            ? `Pinning ${okCount} Important file(s) — syncing to ${lastProvider || 'cloud'}`
            : `Pinned ${okCount} file(s) Important${lastProvider ? ` in ${lastProvider}` : ''}`
          : `Unpinned Important on ${okCount} file(s)`,
        'ok'
      );
      loadFiles(true);
    } catch (err: any) {
      showToast(err?.message || 'Failed to update Important status', 'danger');
    }
  }, [deviceId, volumeKey, isOnline, showToast, loadFiles]);

  const handleRenameEntry = useCallback((entry: FileEntry) => {
    setRenameValue(entry.name);
    setRenameTarget(entry);
  }, []);

  const handleMoveEntry = useCallback(
    (entry: FileEntry) => {
      setMoveValue(currentPath);
      setMoveTarget(entry);
    },
    [currentPath]
  );

  const handleDeleteEntry = useCallback((entry: FileEntry) => {
    setDeleteTargets([entry.relativePath]);
  }, []);

  const gridRows = useMemo(() => {
    const rows: FileEntry[][] = [];
    for (let i = 0; i < entries.length; i += gridCols) {
      rows.push(entries.slice(i, i + gridCols));
    }
    return rows;
  }, [entries, gridCols]);

  const dateSections = useMemo(() => {
    if (sortBy !== 'modifiedAt') return null;
    const today = new Date();
    const yest = new Date(today);
    yest.setDate(today.getDate() - 1);
    const fmtYmd = (d: Date) =>
      `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
    const todayYmd = fmtYmd(today);
    const yestYmd = fmtYmd(yest);

    const groups = new Map<string, { key: string; label: string; items: FileEntry[] }>();
    for (const e of entries) {
      if (e.isDir) {
        const g = groups.get('__folders__') || { key: '__folders__', label: 'Folders', items: [] };
        g.items.push(e);
        groups.set('__folders__', g);
        continue;
      }
      const d = e.modifiedAt ? new Date(e.modifiedAt) : null;
      const valid = d && !Number.isNaN(d.getTime());
      const key = valid ? fmtYmd(d!) : 'unknown';
      const label = !valid
        ? 'Unknown Date'
        : key === todayYmd
          ? 'Today'
          : key === yestYmd
            ? 'Yesterday'
            : d!.toLocaleDateString(undefined, { weekday: 'short', month: 'short', day: 'numeric', year: 'numeric' });
      const g = groups.get(key) || { key, label, items: [] };
      g.items.push(e);
      groups.set(key, g);
    }
    return Array.from(groups.values());
  }, [entries, sortBy]);

  const breadcrumbs = currentPath ? currentPath.split('/') : [];

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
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

      {/* Toolbar or Morphed Selection Bar */}
      {selected.size > 0 ? (
        <div className="c-selection-bar" role="region" aria-label="Selection actions">
          <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
            <StatusPill tone="accent" dot>
              <span className="tabular-nums">{selected.size}</span> selected
            </StatusPill>
            <Button variant="ghost" size="sm" onClick={toggleSelectAll}>
              {selected.size === entries.length ? 'Deselect All' : 'Select All'}
            </Button>
          </div>
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
            {selectedFiles.length > 0 && (
              <>
                <Button variant="secondary" size="sm" disabled={!isOnline} onClick={handleBulkDownload}>
                  <Download size={14} strokeWidth={1.75} />
                  Download ({selectedFiles.length})
                </Button>
                <Button
                  variant="secondary"
                  size="sm"
                  disabled={!isOnline}
                  onClick={() => {
                    setSharePasscode('');
                    setShareTargets(selectedFiles);
                  }}
                >
                  <Share2 size={14} strokeWidth={1.75} />
                  Share ({selectedFiles.length})
                </Button>
                <Button
                  variant="secondary"
                  size="sm"
                  onClick={() => handleSaveToCloudLru(selectedFiles)}
                >
                  <Cloud size={14} strokeWidth={1.75} />
                  Save to Cloud LRU ({selectedFiles.length})
                </Button>
                <Button
                  variant="secondary"
                  size="sm"
                  onClick={() => handleBulkPinImportant(selectedFiles)}
                >
                  <ShieldCheck size={14} strokeWidth={1.75} />
                  Pin Important ({selectedFiles.length})
                </Button>
              </>
            )}
            {selectedEntries.length === 1 && (
              <>
                <Button variant="secondary" size="sm" disabled={!isOnline} onClick={() => handleRenameEntry(selectedEntries[0])}>
                  <Pencil size={14} strokeWidth={1.75} />
                  Rename
                </Button>
                <Button variant="secondary" size="sm" disabled={!isOnline} onClick={() => handleMoveEntry(selectedEntries[0])}>
                  <Move size={14} strokeWidth={1.75} />
                  Move
                </Button>
              </>
            )}
            <Button variant="danger" size="sm" disabled={!isOnline} onClick={() => setDeleteTargets(Array.from(selected))}>
              <Trash2 size={14} strokeWidth={1.75} />
              Delete ({selected.size})
            </Button>
            <Button variant="ghost" size="sm" onClick={() => setSelected(new Set())}>
              Clear
            </Button>
          </div>
        </div>
      ) : (
        <Card variant="compact" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', gap: 8 }}>
            <SearchField
              value={search}
              onChange={setSearch}
              placeholder={`Search ${title.toLowerCase()}...`}
              ariaLabel="Search files"
            />

            <div className="c-scroll-row" style={{ gap: 8 }}>
              <SegmentedControl
                ariaLabel="Storage volume"
                value={volumeKey}
                onChange={(v) => {
                  setVolumeKey(v);
                  setCurrentPath('');
                }}
                options={[
                  { value: 'internal', label: 'Internal' },
                  { value: 'microsd', label: 'SD Card' },
                ]}
              />

              <SegmentedControl
                ariaLabel="Category filter"
                value={activeCategory}
                onChange={setActiveCategory}
                options={[
                  { value: 'all', label: 'All' },
                  { value: 'image', label: 'Photos' },
                  { value: 'video', label: 'Videos' },
                  { value: 'document', label: 'Docs' },
                ]}
              />

              <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                <input
                  type="date"
                  value={gotoDate}
                  onChange={(e) => setGotoDate(e.target.value)}
                  aria-label="Go to date"
                  title="Go to date"
                  style={{ padding: '5px 8px', fontSize: '0.8rem', height: 32 }}
                />
                {gotoDate && (
                  <>
                    <Button
                      variant="secondary"
                      size="sm"
                      onClick={() => setDateFilterMode((m) => (m === 'exact' ? 'upto' : 'exact'))}
                      title="Toggle between exact date and jump to date & older"
                    >
                      {dateFilterMode === 'exact' ? 'On date' : '≤ Date'}
                    </Button>
                    <Button
                      variant="ghost"
                      size="sm"
                      onClick={() => setGotoDate('')}
                      aria-label="Clear date filter"
                    >
                      ×
                    </Button>
                  </>
                )}
              </div>

              <div style={{ position: 'relative' }}>
                <Button
                  variant="secondary"
                  size="sm"
                  onClick={() => setSortMenuOpen((o) => !o)}
                  aria-expanded={sortMenuOpen}
                >
                  <SlidersHorizontal size={14} strokeWidth={1.75} />
                  Sort: {sortBy === 'modifiedAt' ? 'Date' : sortBy} {sortOrder === 'asc' ? '↑' : '↓'}
                </Button>

                {sortMenuOpen && (
                  <Card
                    variant="compact"
                    elevated
                    style={{
                      position: 'absolute',
                      right: 0,
                      top: 'calc(100% + 6px)',
                      width: 220,
                      zIndex: 35,
                      display: 'flex',
                      flexDirection: 'column',
                      gap: 10,
                    }}
                  >
                    <div style={{ fontSize: 11, fontWeight: 600, color: 'var(--muted)', textTransform: 'uppercase' }}>
                      Sort By
                    </div>
                    <select
                      className="c-select"
                      value={sortBy}
                      onChange={(e) => setSortBy(e.target.value as SortBy)}
                      aria-label="Sort field"
                    >
                      <option value="name">Name</option>
                      <option value="size">Size</option>
                      <option value="modifiedAt">Modified</option>
                      <option value="type">Type</option>
                    </select>
                    <Button
                      variant="secondary"
                      size="sm"
                      onClick={() => setSortOrder((o) => (o === 'asc' ? 'desc' : 'asc'))}
                    >
                      <ArrowUpDown size={14} strokeWidth={1.75} />
                      {sortOrder === 'asc' ? 'Ascending' : 'Descending'}
                    </Button>
                    <label
                      style={{
                        display: 'flex',
                        alignItems: 'center',
                        gap: 8,
                        fontSize: 'var(--text-xs)',
                        color: 'var(--text)',
                        cursor: 'pointer',
                      }}
                    >
                      <input
                        type="checkbox"
                        checked={autoRetry}
                        onChange={(e) => {
                          setAutoRetry(e.target.checked);
                          localStorage.setItem('cloudora_auto_retry', String(e.target.checked));
                        }}
                      />
                      Auto-retry failed chunks
                    </label>
                    <Button variant="ghost" size="sm" onClick={() => setSortMenuOpen(false)}>
                      Done
                    </Button>
                  </Card>
                )}
              </div>

              <SegmentedControl
                ariaLabel="View layout"
                value={layout}
                onChange={setLayout}
                options={[
                  { value: 'list', label: <List size={14} strokeWidth={1.75} />, ariaLabel: 'List view' },
                  { value: 'grid', label: <Grid size={14} strokeWidth={1.75} />, ariaLabel: 'Grid view' },
                ]}
              />

              <IconButton
                aria-label="Refresh files"
                title="Refresh"
                onClick={() => loadFiles(true)}
              >
                <RefreshCw size={15} strokeWidth={1.75} />
              </IconButton>

              <IconButton
                aria-label="New Folder"
                title="New Folder"
                onClick={() => {
                  setNewFolderName('');
                  setNewFolderOpen(true);
                }}
              >
                <FolderPlus size={15} strokeWidth={1.75} />
              </IconButton>

              <Button
                variant="secondary"
                size="sm"
                className="c-desktop-flex"
                onClick={() => folderInputRef.current?.click()}
                title="Backup new files from a folder"
              >
                Backup Folder
              </Button>

              <Button
                variant="primary"
                size="sm"
                className="c-desktop-flex"
                onClick={() => fileInputRef.current?.click()}
              >
                <Upload size={14} strokeWidth={1.75} />
                Upload
              </Button>
            </div>
          </div>

          {breadcrumbs.length > 0 && (
            <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap', paddingTop: 6, borderTop: '1px solid var(--border-subtle)' }}>
              <Button variant="ghost" size="sm" onClick={() => setCurrentPath('')}>
                {volumeKey === 'internal' ? 'Internal' : 'SD Card'}
              </Button>
              {breadcrumbs.map((part, idx) => {
                const pathUpTo = breadcrumbs.slice(0, idx + 1).join('/');
                return (
                  <React.Fragment key={pathUpTo}>
                    <span style={{ color: 'var(--muted)' }}>/</span>
                    <Button variant="ghost" size="sm" onClick={() => setCurrentPath(pathUpTo)}>
                      {part}
                    </Button>
                  </React.Fragment>
                );
              })}
            </div>
          )}
        </Card>
      )}

      {/* Upload Queue */}
      {uploadJobs.length > 0 && (
        <Card variant="compact" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <strong style={{ fontSize: 'var(--text-sm)' }}>Upload Queue &amp; Resume Tracker</strong>
            <Button
              variant="ghost"
              size="sm"
              onClick={() => setUploadJobs((prev) => prev.filter((j) => j.status === 'uploading' || j.status === 'paused'))}
            >
              Clear Finished
            </Button>
          </div>
          {uploadJobs.map((job) => {
            const pct = job.file.size > 0 ? Math.min(100, Math.round((job.offset / job.file.size) * 100)) : 100;
            return (
              <div
                key={job.id}
                style={{
                  background: 'var(--surface-2)',
                  padding: 12,
                  borderRadius: 'var(--radius-control)',
                  border: '1px solid var(--border)',
                  display: 'flex',
                  flexDirection: 'column',
                  gap: 8,
                }}
              >
                <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                  <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap', fontWeight: 500 }}>
                    {job.file.name}
                  </span>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                    <StatusPill tone={job.status === 'completed' ? 'ok' : job.status === 'failed' ? 'danger' : 'warn'}>
                      <span className="tabular-nums">{job.status} {pct}%</span>
                    </StatusPill>
                    {job.status === 'uploading' && (
                      <IconButton aria-label="Pause upload" onClick={() => pausedJobsRef.current.add(job.id)} style={{ width: 32, height: 32 }}>
                        <Pause size={13} strokeWidth={1.75} />
                      </IconButton>
                    )}
                    {(job.status === 'paused' || job.status === 'failed') && (
                      <IconButton aria-label="Resume upload" onClick={() => runChunkedUpload(job)} style={{ width: 32, height: 32 }}>
                        <RotateCcw size={13} strokeWidth={1.75} />
                      </IconButton>
                    )}
                    {job.status !== 'completed' && (
                      <IconButton
                        variant="danger"
                        aria-label="Cancel upload"
                        onClick={async () => {
                          pausedJobsRef.current.add(job.id);
                          if (job.transferId) {
                            await apiFetch(`/api/transfers/${job.transferId}/cancel`, { method: 'POST' }).catch(() => {});
                          }
                          setUploadJobs((prev) => prev.filter((x) => x.id !== job.id));
                        }}
                        style={{ width: 32, height: 32 }}
                      >
                        <XCircle size={13} strokeWidth={1.75} />
                      </IconButton>
                    )}
                  </div>
                </div>
                <ProgressBar
                  percent={pct}
                  tone={job.status === 'completed' ? 'ok' : job.status === 'failed' ? 'danger' : 'accent'}
                />
                <div className="tabular-nums" style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)', display: 'flex', justifyContent: 'space-between' }}>
                  <span>{formatBytes(job.offset)} / {formatBytes(job.file.size)}</span>
                  <span>{job.speedBps > 0 ? `${formatBytes(job.speedBps)}/s` : job.error || ''}</span>
                </div>
              </div>
            );
          })}
        </Card>
      )}

      {stale && (
        <Card variant="compact" style={{ borderColor: 'var(--warn)', background: 'var(--warn-soft)' }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 10, color: 'var(--warn)', fontSize: 'var(--text-xs)' }}>
            <AlertTriangle size={18} strokeWidth={1.75} />
            <span>
              Redmi is offline — showing cached metadata. Downloads and file mutations wait for reconnect, while uploads are staged via Tigris for automatic delivery.
            </span>
          </div>
        </Card>
      )}

      {error && (
        <Card variant="compact" style={{ borderColor: 'var(--danger)', background: 'var(--danger-soft)' }}>
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 12 }}>
            <span style={{ color: 'var(--danger)', fontSize: 'var(--text-sm)' }}>{error}</span>
            <Button variant="secondary" size="sm" onClick={() => loadFiles(true)}>Retry</Button>
          </div>
        </Card>
      )}

      {/* Main File Browser Dropzone */}
      <Card
        className="c-dropzone"
        style={{ padding: layout === 'list' ? 0 : 16, overflow: 'hidden' }}
        onDragOver={(e) => {
          e.preventDefault();
          setIsDragging(true);
        }}
        onDragLeave={() => setIsDragging(false)}
        onDrop={async (e) => {
          e.preventDefault();
          setIsDragging(false);
          const dtItems = e.dataTransfer.items;
          if (dtItems && dtItems.length > 0 && typeof dtItems[0].webkitGetAsEntry === 'function') {
            const collected: File[] = [];
            const walkEntry = async (entry: FileSystemEntry, prefix: string): Promise<void> => {
              if (entry.isFile) {
                await new Promise<void>((resolve) => {
                  (entry as FileSystemFileEntry).file(
                    (f) => {
                      const rel = prefix ? `${prefix}/${f.name}` : f.name;
                      try {
                        Object.defineProperty(f, 'relativePath', { value: rel, configurable: true });
                      } catch {
                        // ignore read-only error
                      }
                      collected.push(f);
                      resolve();
                    },
                    () => resolve()
                  );
                });
              } else if (entry.isDirectory) {
                const dirReader = (entry as FileSystemDirectoryEntry).createReader();
                const nextPrefix = prefix ? `${prefix}/${entry.name}` : entry.name;
                // readEntries() returns at most ~100 entries per call in Chromium; drain until empty
                while (true) {
                  const batch = await new Promise<FileSystemEntry[]>((resolve) => {
                    dirReader.readEntries((ents) => resolve(ents), () => resolve([]));
                  });
                  if (batch.length === 0) break;
                  for (const child of batch) {
                    await walkEntry(child, nextPrefix);
                  }
                }
              }
            };
            const roots: FileSystemEntry[] = [];
            for (let i = 0; i < dtItems.length; i += 1) {
              const ent = dtItems[i].webkitGetAsEntry();
              if (ent) roots.push(ent);
            }
            for (const r of roots) {
              await walkEntry(r, '');
            }
            if (collected.length > 0) {
              handleUpload(collected);
              return;
            }
          }
          if (e.dataTransfer.files?.length) {
            handleUpload(e.dataTransfer.files);
          }
        }}
      >
        {isDragging && (
          <div className="c-drop-overlay">
            <Upload size={32} strokeWidth={1.75} color="var(--accent-2)" />
            <div style={{ fontSize: 'var(--text-base)', fontWeight: 600 }}>Drop files to upload</div>
            <div style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              Uploading to {volumeKey === 'internal' ? 'Internal' : 'SD Card'} {currentPath ? `/${currentPath}` : ''}
            </div>
          </div>
        )}

        {loading ? (
          layout === 'list' ? <FileListSkeleton /> : <FileGridSkeleton />
        ) : entries.length === 0 ? (
          <EmptyState
            icon={<FolderOpen size={26} strokeWidth={1.75} />}
            title="This folder is empty"
            description="Drag and drop files here or click Upload to store files directly on your Redmi."
            action={
              <Button variant="primary" onClick={() => fileInputRef.current?.click()}>
                <Upload size={15} strokeWidth={1.75} />
                Upload Files
              </Button>
            }
          />
        ) : layout === 'list' ? (
          <div role="table" aria-label="Files list">
            <div className="c-file-row c-file-row--header" role="row">
              <div>
                <input
                  type="checkbox"
                  checked={entries.length > 0 && selected.size === entries.length}
                  onChange={toggleSelectAll}
                  aria-label="Select all files"
                  style={{ width: 16, height: 16, accentColor: 'var(--accent)', cursor: 'pointer' }}
                />
              </div>
              <div>Name</div>
              <div>Size</div>
              <div className="c-file-row__date">Modified</div>
              <div style={{ textAlign: 'right' }}>Actions</div>
            </div>
            {dateSections ? (
              <div style={{ display: 'flex', flexDirection: 'column' }}>
                {dateSections.map((sec) => (
                  <React.Fragment key={sec.key}>
                    <div
                      style={{
                        padding: '10px 12px 6px',
                        fontSize: '0.82rem',
                        fontWeight: 600,
                        color: 'var(--text)',
                        borderBottom: '1px solid var(--border-subtle)',
                        display: 'flex',
                        justifyContent: 'space-between',
                        alignItems: 'center',
                      }}
                    >
                      <span>{sec.label}</span>
                      <span style={{ color: 'var(--muted)', fontSize: '0.75rem', fontWeight: 500 }}>
                        {sec.items.length} {sec.items.length === 1 ? 'item' : 'items'}
                      </span>
                    </div>
                    {sec.items.map((e) => (
                      <FileRow
                        key={e.relativePath}
                        entry={e}
                        isOnline={isOnline}
                        selected={selected.has(e.relativePath)}
                        onDownload={handleDownloadEntry}
                        onToggleSelect={handleToggleSelect}
                        onOpen={handleOpenEntry}
                        onShare={handleShareEntry}
                        onRename={handleRenameEntry}
                        onMove={handleMoveEntry}
                        onDelete={handleDeleteEntry}
                        onOpenMenu={setSheetEntry}
                      />
                    ))}
                  </React.Fragment>
                ))}
              </div>
            ) : (
              <VirtualList
                items={entries}
                itemHeight={52}
                getKey={(e) => e.relativePath}
                renderItem={(e) => (
                  <FileRow
                    entry={e}
                    isOnline={isOnline}
                    selected={selected.has(e.relativePath)}
                    onDownload={handleDownloadEntry}
                    onToggleSelect={handleToggleSelect}
                    onOpen={handleOpenEntry}
                    onShare={handleShareEntry}
                    onRename={handleRenameEntry}
                    onMove={handleMoveEntry}
                    onDelete={handleDeleteEntry}
                    onOpenMenu={setSheetEntry}
                  />
                )}
              />
            )}
          </div>
        ) : (
          <div ref={gridContainerRef}>
            {dateSections ? (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 18 }}>
                {dateSections.map((sec) => (
                  <section key={sec.key} style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
                    <div
                      style={{
                        display: 'flex',
                        justifyContent: 'space-between',
                        alignItems: 'center',
                        padding: '2px 2px',
                      }}
                    >
                      <span style={{ fontSize: '0.9rem', fontWeight: 600, color: 'var(--text)' }}>{sec.label}</span>
                      <span style={{ fontSize: '0.76rem', color: 'var(--muted)' }}>
                        {sec.items.length} {sec.items.length === 1 ? 'item' : 'items'}
                      </span>
                    </div>
                    <div
                      style={{
                        display: 'grid',
                        gridTemplateColumns: `repeat(${gridCols}, minmax(0, 1fr))`,
                        gap: 16,
                      }}
                    >
                      {sec.items.map((e) => (
                        <FileCard
                          key={e.relativePath}
                          entry={e}
                          deviceId={deviceId}
                          isOnline={isOnline}
                          selected={selected.has(e.relativePath)}
                          onDownload={handleDownloadEntry}
                          onToggleSelect={handleToggleSelect}
                          onOpen={handleOpenEntry}
                          onShare={handleShareEntry}
                          onRename={handleRenameEntry}
                          onMove={handleMoveEntry}
                          onDelete={handleDeleteEntry}
                          onOpenMenu={setSheetEntry}
                        />
                      ))}
                    </div>
                  </section>
                ))}
              </div>
            ) : (
              <VirtualList
                items={gridRows}
                itemHeight={gridRowHeight}
                getKey={(row) => row.map((r) => r.relativePath).join('|')}
                renderItem={(row) => (
                  <div
                    style={{
                      display: 'grid',
                      gridTemplateColumns: `repeat(${gridCols}, minmax(0, 1fr))`,
                      gap: 16,
                      marginBottom: 16,
                    }}
                  >
                    {row.map((e) => (
                      <FileCard
                        key={e.relativePath}
                        entry={e}
                        deviceId={deviceId}
                        isOnline={isOnline}
                        selected={selected.has(e.relativePath)}
                        onDownload={handleDownloadEntry}
                        onToggleSelect={handleToggleSelect}
                        onOpen={handleOpenEntry}
                        onShare={handleShareEntry}
                        onRename={handleRenameEntry}
                        onMove={handleMoveEntry}
                        onDelete={handleDeleteEntry}
                        onOpenMenu={setSheetEntry}
                      />
                    ))}
                  </div>
                )}
              />
            )}
          </div>
        )}
      </Card>

      {/* Full-Screen File Viewer */}
      {previewEntry && (() => {
        const previewFiles = entries.filter((e) => !e.isDir);
        const currentIdx = previewFiles.findIndex((e) => e.relativePath === previewEntry.relativePath);
        const hasPrev = currentIdx > 0;
        const hasNext = currentIdx >= 0 && currentIdx < previewFiles.length - 1;
        const goPrev = () => { if (hasPrev) openPreview(previewFiles[currentIdx - 1]); };
        const goNext = () => { if (hasNext) openPreview(previewFiles[currentIdx + 1]); };

        return (
          <div
            role="dialog"
            aria-modal="true"
            aria-label={previewEntry.name}
            tabIndex={-1}
            onKeyDown={(ev) => {
              if (ev.key === 'Escape') closePreview();
              else if (ev.key === 'ArrowLeft') goPrev();
              else if (ev.key === 'ArrowRight') goNext();
            }}
            style={{
              position: 'fixed',
              inset: 0,
              zIndex: 1000,
              background: 'rgba(8, 11, 22, 0.92)',
              backdropFilter: 'blur(24px) saturate(160%)',
              WebkitBackdropFilter: 'blur(24px) saturate(160%)',
              display: 'flex',
              flexDirection: 'column',
            }}
          >
            {/* Top Bar */}
            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                gap: 12,
                padding: '12px 16px',
                background: 'var(--surface-strong)',
                backdropFilter: 'blur(24px) saturate(170%)',
                WebkitBackdropFilter: 'blur(24px) saturate(170%)',
                borderBottom: '1px solid var(--border)',
              }}
            >
              <div style={{ display: 'flex', alignItems: 'center', gap: 10, minWidth: 0, flex: 1 }}>
                <IconButton aria-label="Close viewer" onClick={closePreview}>
                  <X size={18} strokeWidth={1.75} />
                </IconButton>
                <div style={{ minWidth: 0 }}>
                  <div style={{ fontWeight: 600, fontSize: '0.95rem', color: 'var(--text)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                    {previewEntry.name}
                  </div>
                  {currentIdx >= 0 && (
                    <div style={{ fontSize: '0.75rem', color: 'var(--muted)' }}>
                      {currentIdx + 1} / {previewFiles.length}
                    </div>
                  )}
                </div>
              </div>
              <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                <Button variant="secondary" size="sm" disabled={!hasPrev} onClick={goPrev} aria-label="Previous file">
                  <ChevronLeft size={16} strokeWidth={1.75} />
                  Prev
                </Button>
                <Button variant="secondary" size="sm" disabled={!hasNext} onClick={goNext} aria-label="Next file">
                  Next
                  <ChevronRight size={16} strokeWidth={1.75} />
                </Button>
                <Button variant="primary" size="sm" onClick={() => handleDownloadEntry(previewEntry)}>
                  <Download size={14} strokeWidth={1.75} />
                  Decrypt &amp; Download
                </Button>
              </div>
            </div>

            {/* Full-Screen Stage */}
            <div
              style={{
                position: 'relative',
                flex: 1,
                minHeight: 0,
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
                padding: 16,
                overflow: 'auto',
              }}
            >
              {hasPrev && (
                <button
                  type="button"
                  onClick={goPrev}
                  aria-label="Previous file"
                  style={{
                    position: 'absolute',
                    left: 14,
                    top: '50%',
                    transform: 'translateY(-50%)',
                    zIndex: 10,
                    width: 44,
                    height: 44,
                    borderRadius: '50%',
                    background: 'rgba(22, 27, 34, 0.85)',
                    border: '1px solid var(--border)',
                    color: '#f0f6fc',
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'center',
                    cursor: 'pointer',
                  }}
                >
                  <ChevronLeft size={22} />
                </button>
              )}

              {isImagePreview(previewEntry) && previewBlobUrl && (
                <img
                  src={previewBlobUrl}
                  alt={previewEntry.name}
                  style={{ maxWidth: '100%', maxHeight: '100%', objectFit: 'contain', borderRadius: 8 }}
                />
              )}
              {isVideoPreview(previewEntry) && previewBlobUrl && (
                <div style={{ position: 'relative', display: 'flex', flexDirection: 'column', alignItems: 'center', width: '100%', height: '100%', justifyContent: 'center' }}>
                  {previewIsPartial && (
                    <div
                      style={{
                        position: 'absolute',
                        top: 12,
                        zIndex: 12,
                        display: 'flex',
                        alignItems: 'center',
                        gap: 10,
                        background: 'rgba(13, 17, 23, 0.85)',
                        border: '1px solid var(--border)',
                        borderRadius: 999,
                        padding: '6px 14px',
                        fontSize: 'var(--text-xs)',
                      }}
                    >
                      <span>1-min 360p preview</span>
                      <Button
                        variant="primary"
                        size="sm"
                        onClick={() => openPreview(previewEntry, 'original', 'continue', 0)}
                      >
                        Watch Full Video
                      </Button>
                    </div>
                  )}
                  <video
                    key={`${previewEntry.relativePath}:${previewBlobUrl}`}
                    src={previewBlobUrl}
                    controls
                    autoPlay
                    onLoadedMetadata={(ev) => {
                      if (previewSeekSec > 0 && ev.currentTarget.duration > previewSeekSec) {
                        ev.currentTarget.currentTime = previewSeekSec;
                      }
                    }}
                    onEnded={() => {
                      if (previewIsPartial) {
                        openPreview(previewEntry, 'original', 'continue', 60);
                      }
                    }}
                    style={{ maxWidth: '100%', maxHeight: '100%', width: '100%', borderRadius: 8 }}
                  />
                </div>
              )}
              {isAudioEntry(previewEntry) && previewBlobUrl && (
                <Card elevated style={{ maxWidth: 460, width: '100%', textAlign: 'center', display: 'flex', flexDirection: 'column', gap: 14 }}>
                  <div style={{ fontWeight: 600, fontSize: '1rem' }}>{previewEntry.name}</div>
                  <audio key={previewEntry.relativePath} src={previewBlobUrl} controls autoPlay style={{ width: '100%' }} />
                </Card>
              )}
              {isPdfEntry(previewEntry) && previewBlobUrl && (
                <div style={{ width: '100%', height: '100%', display: 'flex', flexDirection: 'column', gap: 10 }}>
                  <iframe
                    src={previewBlobUrl}
                    title={previewEntry.name}
                    style={{ width: '100%', flex: 1, minHeight: 0, border: 'none', borderRadius: 8, background: '#fff' }}
                  />
                </div>
              )}
              {isSpreadsheetEntry(previewEntry) && (
                <div style={{ width: '100%', height: '100%', display: 'flex', flexDirection: 'column', gap: 10 }}>
                  {sheetLoading ? (
                    <Card elevated style={{ margin: 'auto', textAlign: 'center' }}>
                      <div style={{ color: 'var(--muted)' }}>Parsing spreadsheet...</div>
                    </Card>
                  ) : sheetError ? (
                    <Card elevated style={{ margin: 'auto', textAlign: 'center' }}>
                      <div style={{ color: 'var(--danger)' }}>{sheetError}</div>
                    </Card>
                  ) : previewSheets.length === 0 ? (
                    <Card elevated style={{ margin: 'auto', textAlign: 'center' }}>
                      <div style={{ color: 'var(--muted)' }}>No sheets found in this workbook.</div>
                    </Card>
                  ) : (
                    <>
                      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
                        <div className="c-scroll-row" style={{ gap: 6 }}>
                          {previewSheets.map((s, idx) => (
                            <button
                              key={s.name}
                              type="button"
                              className={`c-chip ${activeSheetIdx === idx ? 'is-active' : ''}`}
                              onClick={() => setActiveSheetIdx(idx)}
                            >
                              {s.name}
                            </button>
                          ))}
                        </div>
                        <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
                          {previewSheets[activeSheetIdx]?.rows.length || 0} rows
                        </span>
                      </div>
                      <div
                        className="c-card c-card--compact"
                        style={{ flex: 1, minHeight: 0, overflow: 'auto', padding: 0 }}
                      >
                        <table className="c-table">
                          <tbody>
                            {(previewSheets[activeSheetIdx]?.rows || []).map((row, rIdx) => (
                              <tr key={rIdx} style={rIdx === 0 ? { background: 'var(--surface-2)', fontWeight: 600 } : undefined}>
                                {row.map((cell, cIdx) => (
                                  <td key={cIdx} style={{ whiteSpace: 'nowrap', maxWidth: 280, overflow: 'hidden', textOverflow: 'ellipsis' }}>
                                    {cell}
                                  </td>
                                ))}
                              </tr>
                            ))}
                          </tbody>
                        </table>
                      </div>
                    </>
                  )}
                </div>
              )}
              {isTextLikeEntry(previewEntry) && (
                <pre
                  style={{
                    width: '100%',
                    maxWidth: 960,
                    height: '100%',
                    background: 'var(--surface)',
                    padding: 18,
                    borderRadius: 12,
                    border: '1px solid var(--border)',
                    overflow: 'auto',
                    fontSize: '0.85rem',
                    margin: 0,
                    whiteSpace: 'pre-wrap',
                    wordBreak: 'break-word',
                  }}
                >
                  {previewText || 'Loading...'}
                </pre>
              )}
              {!isImagePreview(previewEntry) &&
                !isVideoPreview(previewEntry) &&
                !isAudioEntry(previewEntry) &&
                !isPdfEntry(previewEntry) &&
                !isSpreadsheetEntry(previewEntry) &&
                !isTextLikeEntry(previewEntry) && (
                  <Card elevated style={{ maxWidth: 440, width: '100%', textAlign: 'center', display: 'flex', flexDirection: 'column', gap: 12, alignItems: 'center' }}>
                    <div style={{ fontWeight: 600, fontSize: '1rem', wordBreak: 'break-word' }}>{previewEntry.name}</div>
                    <div style={{ color: 'var(--muted)', fontSize: '0.85rem' }}>
                      {formatBytes(previewEntry.size)} · {previewEntry.mimeCategory.toUpperCase()}
                    </div>
                    <div style={{ display: 'flex', gap: 10, flexWrap: 'wrap', justifyContent: 'center' }}>
                      <a
                        href={downloadUrl(previewEntry, true)}
                        target="_blank"
                        rel="noopener noreferrer"
                        className="c-btn c-btn--secondary"
                      >
                        Open in Browser
                      </a>
                      <a href={downloadUrl(previewEntry)} className="c-btn c-btn--primary">
                        <Download size={16} strokeWidth={1.75} />
                        Download File
                      </a>
                    </div>
                  </Card>
                )}

              {hasNext && (
                <button
                  type="button"
                  onClick={goNext}
                  aria-label="Next file"
                  style={{
                    position: 'absolute',
                    right: 14,
                    top: '50%',
                    transform: 'translateY(-50%)',
                    zIndex: 10,
                    width: 44,
                    height: 44,
                    borderRadius: '50%',
                    background: 'rgba(22, 27, 34, 0.85)',
                    border: '1px solid var(--border)',
                    color: '#f0f6fc',
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'center',
                    cursor: 'pointer',
                  }}
                >
                  <ChevronRight size={22} />
                </button>
              )}
            </div>
          </div>
        );
      })()}

      {/* File Overflow / Mobile Actions Sheet */}
      <BottomSheet
        open={Boolean(sheetEntry)}
        onClose={() => setSheetEntry(null)}
        maxWidth={420}
        title={sheetEntry?.name || ''}
      >
        {sheetEntry && (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
            {!sheetEntry.isDir && (
              <>
                <Button variant="secondary" onClick={() => { const e = sheetEntry; setSheetEntry(null); openPreview(e); }} style={{ justifyContent: 'flex-start' }}>
                  <Eye size={16} strokeWidth={1.75} />
                  Preview
                </Button>
                <a
                  href={downloadUrl(sheetEntry)}
                  className="c-btn c-btn--secondary"
                  style={{ justifyContent: 'flex-start' }}
                  onClick={() => setSheetEntry(null)}
                >
                  <Download size={16} strokeWidth={1.75} />
                  Download
                </a>
                <Button variant="secondary" onClick={() => { const e = sheetEntry; setSheetEntry(null); handleShareEntry(e); }} style={{ justifyContent: 'flex-start' }}>
                  <Share2 size={16} strokeWidth={1.75} />
                  Encrypted Share
                </Button>
                {sheetEntry.entryId && (
                  <>
                    <Button
                      variant="secondary"
                      onClick={async () => {
                        const e = sheetEntry;
                        setSheetEntry(null);
                        try {
                          const nextPin = !e.pinnedImportant;
                          const pinRes = await apiFetch<{ status?: string; provider?: string | null; needsAgentSync?: boolean }>(
                            `/api/files/${encodeURIComponent(e.entryId!)}/pin`,
                            {
                              method: 'PATCH',
                              body: JSON.stringify({ deviceId, volumeKey, pinnedImportant: nextPin }),
                            }
                          );
                          showToast(
                            nextPin
                              ? pinRes.status === 'syncing_to_cloud'
                                ? `Marked Important — syncing to ${pinRes.provider || 'cloud'}`
                                : `Marked Important (protected in ${pinRes.provider || 'cloud'})`
                              : 'Removed Important protection',
                            'ok'
                          );
                          loadFiles(true);
                        } catch (err: any) {
                          showToast(err?.message || 'Failed to update Important status', 'danger');
                        }
                      }}
                      style={{ justifyContent: 'flex-start' }}
                    >
                      <ShieldCheck size={16} strokeWidth={1.75} />
                      {sheetEntry.pinnedImportant ? 'Unpin Important' : 'Pin Important (Keep Protected)'}
                    </Button>
                    <Button
                      variant="secondary"
                      onClick={() => {
                        const e = sheetEntry;
                        setSheetEntry(null);
                        handleSaveToCloudLru([e]);
                      }}
                      style={{ justifyContent: 'flex-start' }}
                    >
                      <Cloud size={16} strokeWidth={1.75} />
                      Save to Cloud LRU
                    </Button>
                  </>
                )}
              </>
            )}
            <Button variant="secondary" onClick={() => { const e = sheetEntry; setSheetEntry(null); handleRenameEntry(e); }} style={{ justifyContent: 'flex-start' }}>
              <Pencil size={16} strokeWidth={1.75} />
              Rename
            </Button>
            <Button variant="secondary" onClick={() => { const e = sheetEntry; setSheetEntry(null); handleMoveEntry(e); }} style={{ justifyContent: 'flex-start' }}>
              <Move size={16} strokeWidth={1.75} />
              Move
            </Button>
            <Button variant="danger" onClick={() => { const e = sheetEntry; setSheetEntry(null); handleDeleteEntry(e); }} style={{ justifyContent: 'flex-start' }}>
              <Trash2 size={16} strokeWidth={1.75} />
              Delete
            </Button>
          </div>
        )}
      </BottomSheet>

      {/* New Folder Sheet */}
      <BottomSheet open={newFolderOpen} onClose={() => setNewFolderOpen(false)} maxWidth={420} title="Create New Folder">
        <form onSubmit={submitCreateFolder} style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
          <input
            type="text"
            className="c-input"
            autoFocus
            required
            placeholder="Folder name"
            value={newFolderName}
            onChange={(e) => setNewFolderName(e.target.value)}
          />
          <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
            <Button variant="ghost" onClick={() => setNewFolderOpen(false)}>Cancel</Button>
            <Button type="submit" variant="primary">Create Folder</Button>
          </div>
        </form>
      </BottomSheet>

      {/* Rename Sheet */}
      <BottomSheet open={Boolean(renameTarget)} onClose={() => setRenameTarget(null)} maxWidth={420} title="Rename Item">
        <form onSubmit={submitRename} style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
          <input
            type="text"
            className="c-input"
            autoFocus
            required
            value={renameValue}
            onChange={(e) => setRenameValue(e.target.value)}
          />
          <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
            <Button variant="ghost" onClick={() => setRenameTarget(null)}>Cancel</Button>
            <Button type="submit" variant="primary">Rename</Button>
          </div>
        </form>
      </BottomSheet>

      {/* Move Sheet */}
      <BottomSheet open={Boolean(moveTarget)} onClose={() => setMoveTarget(null)} maxWidth={420} title="Move Item">
        <form onSubmit={submitMove} style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
          <label style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
            <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              Target folder relative path (leave blank for volume root)
            </span>
            <input
              type="text"
              className="c-input"
              autoFocus
              value={moveValue}
              onChange={(e) => setMoveValue(e.target.value)}
              placeholder="e.g. Photos/2026"
            />
          </label>
          <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
            <Button variant="ghost" onClick={() => setMoveTarget(null)}>Cancel</Button>
            <Button type="submit" variant="primary">Move Here</Button>
          </div>
        </form>
      </BottomSheet>

      {/* Share Passcode Sheet */}
      <BottomSheet open={Boolean(shareTargets)} onClose={() => setShareTargets(null)} maxWidth={440} title="Create Encrypted Share">
        <form onSubmit={submitShare} style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
          <p style={{ margin: 0, fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
            Sharing {shareTargets?.length === 1 ? `"${shareTargets[0].name}"` : `${shareTargets?.length ?? 0} files`}. Expires in 24 hours.
          </p>
          <label style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
            <span style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              Share Passcode (optional — leave blank to auto-generate)
            </span>
            <input
              type="text"
              className="c-input"
              autoFocus
              value={sharePasscode}
              onChange={(e) => setSharePasscode(e.target.value)}
              placeholder="Auto-generate secure passcode"
            />
          </label>
          <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
            <Button variant="ghost" onClick={() => setShareTargets(null)}>Cancel</Button>
            <Button type="submit" variant="primary">Create &amp; Share</Button>
          </div>
        </form>
      </BottomSheet>

      {/* Delete Confirmation Sheet */}
      <BottomSheet open={Boolean(deleteTargets)} onClose={() => setDeleteTargets(null)} maxWidth={420} title="Delete Permanently?">
        <p style={{ margin: '0 0 16px', fontSize: 'var(--text-sm)', color: 'var(--muted)' }}>
          Delete {deleteTargets?.length ?? 0} item(s) permanently from Redmi? This cannot be undone.
        </p>
        <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
          <Button variant="ghost" onClick={() => setDeleteTargets(null)}>Cancel</Button>
          <Button variant="danger" onClick={confirmDelete}>Delete Permanently</Button>
        </div>
      </BottomSheet>

      {/* Video Download Quality Chooser */}
      <BottomSheet
        open={Boolean(downloadQualityTarget)}
        onClose={() => setDownloadQualityTarget(null)}
        maxWidth={440}
        title="Choose Download Quality"
      >
        <p style={{ margin: '0 0 16px', fontSize: 'var(--text-sm)', color: 'var(--muted)' }}>
          Choose how to download <strong>{downloadQualityTarget?.name}</strong>:
        </p>
        <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          <Button
            variant="secondary"
            onClick={() => {
              const target = downloadQualityTarget;
              setDownloadQualityTarget(null);
              if (target) performDownloadEntry(target, 'standard');
            }}
          >
            Standard (360p B2 Cache, Fast — no Agent wake-up)
          </Button>
          <Button
            variant="primary"
            onClick={() => {
              const target = downloadQualityTarget;
              setDownloadQualityTarget(null);
              if (target) performDownloadEntry(target, 'original');
            }}
          >
            Original (100% Full Quality from Redmi Agent)
          </Button>
        </div>
      </BottomSheet>

      {/* Mobile Upload FAB */}
      <button
        type="button"
        className="c-fab"
        aria-label="Upload files"
        onClick={() => fileInputRef.current?.click()}
      >
        <Upload size={22} strokeWidth={1.75} />
      </button>
    </div>
  );
};
