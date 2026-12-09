import React, { useEffect, useState } from 'react';
import {
  Archive, Cloud, Download, Eye, File, FileText, Image as ImageIcon,
  MoreHorizontal, Move, Music, Pencil, Play, Share2, ShieldCheck, Trash2, Video,
} from 'lucide-react';
import { Lock } from 'lucide-react';
import { formatBytes } from '../api/client';
import { downloadFromDriveDirect } from '../utils/googleDriveClient';
import { getCachedThumbnail, putCachedThumbnail } from '../utils/localMediaCache';
import {
  createDecryptStream,
  decryptThumbnail,
  decryptV2Chunk,
  E2EE_VERSION_V3,
  encryptThumbnail,
  PLAIN_CHUNK_SIZE,
  SECRETSTREAM_ABYTES,
  unwrapFekWithVaultKey,
  unwrapFileKey,
  V2_OVERHEAD_BYTES,
  V2_PLAIN_CHUNK_SIZE,
  zeroizeBytes,
} from '../crypto/e2ee';
import { useVault } from '../crypto/vaultContext';
import { FileEntry } from '../types';

const IMAGE_EXTS = /\.(jpe?g|png|gif|webp|bmp|svg|avif|heic|heif)$/i;
const VIDEO_EXTS = /\.(mp4|mkv|webm|mov|avi|m4v|3gp)$/i;

export function isImageEntry(entry: FileEntry): boolean {
  return !entry.isDir && (entry.mimeCategory === 'image' || IMAGE_EXTS.test(entry.name));
}

export function isVideoEntry(entry: FileEntry): boolean {
  return !entry.isDir && (entry.mimeCategory === 'video' || VIDEO_EXTS.test(entry.name));
}

export const CrystalFolderIllustration: React.FC<{ size?: number }> = ({ size = 44 }) => (
  <svg width={size} height={size} viewBox="0 0 48 48" fill="none" aria-hidden="true">
    <defs>
      <linearGradient id="cfBack" x1="6" y1="8" x2="42" y2="38" gradientUnits="userSpaceOnUse">
        <stop offset="0%" stopColor="#6366F1" />
        <stop offset="100%" stopColor="#8B5CF6" />
      </linearGradient>
      <linearGradient id="cfFront" x1="4" y1="16" x2="44" y2="42" gradientUnits="userSpaceOnUse">
        <stop offset="0%" stopColor="#818CF8" stopOpacity="0.92" />
        <stop offset="100%" stopColor="#22D3EE" stopOpacity="0.78" />
      </linearGradient>
    </defs>
    <path
      d="M5 13C5 10.2386 7.23858 8 10 8H18.3431C19.6692 8 20.9409 8.52678 21.8787 9.46447L24.4142 12H38C40.7614 12 43 14.2386 43 17V35C43 37.7614 40.7614 40 38 40H10C7.23858 40 5 37.7614 5 35V13Z"
      fill="url(#cfBack)"
    />
    <rect x="7" y="16" width="34" height="22" rx="4" fill="url(#cfFront)" stroke="rgba(255,255,255,0.45)" strokeWidth="1" />
    <path d="M11 21H25" stroke="rgba(255,255,255,0.55)" strokeWidth="2" strokeLinecap="round" />
  </svg>
);

export function EntryTypeIcon({ entry, size = 20 }: { entry: FileEntry; size?: number }) {
  if (entry.isDir) return <CrystalFolderIllustration size={size + 4} />;
  if (isImageEntry(entry)) return <ImageIcon size={size} strokeWidth={1.75} color="#34D399" />;
  if (isVideoEntry(entry)) return <Video size={size} strokeWidth={1.75} color="#22D3EE" />;
  if (entry.mimeCategory === 'pdf') return <FileText size={size} strokeWidth={1.75} color="#FB7185" />;
  if (entry.mimeCategory === 'text' || entry.mimeCategory === 'document') {
    return <FileText size={size} strokeWidth={1.75} color="#FBBF24" />;
  }
  if (entry.mimeCategory === 'audio') return <Music size={size} strokeWidth={1.75} color="#A78BFA" />;
  if (entry.mimeCategory === 'archive') return <Archive size={size} strokeWidth={1.75} color="#818CF8" />;
  return <File size={size} strokeWidth={1.75} color="var(--muted)" />;
}

interface FileCardProps {
  entry: FileEntry;
  deviceId: string;
  isOnline: boolean;
  selected: boolean;
  onDownload: (entry: FileEntry) => void;
  onToggleSelect: (path: string, checked: boolean) => void;
  onOpen: (entry: FileEntry) => void;
  onShare: (entry: FileEntry) => void;
  onRename: (entry: FileEntry) => void;
  onMove: (entry: FileEntry) => void;
  onDelete: (entry: FileEntry) => void;
  onOpenMenu: (entry: FileEntry) => void;
}

export const FileCard: React.FC<FileCardProps> = React.memo(
  ({
    entry,
    deviceId,
    isOnline,
    selected,
    onDownload,
    onToggleSelect,
    onOpen,
    onShare,
    onRename,
    onMove,
    onDelete,
    onOpenMenu,
  }) => {
    const isImage = isImageEntry(entry);
    const isVideo = isVideoEntry(entry);
    const isMedia = isImage || isVideo;
    const { vrk, userId, getVaultKeyById } = useVault();
    const [thumbObjUrl, setThumbObjUrl] = useState<string | null>(null);
    const [imgStage, setImgStage] = useState<'thumb' | 'failed'>('thumb');

    useEffect(() => {
      let cancelled = false;
      let createdUrl: string | null = null;
      if (!isMedia) {
        setThumbObjUrl(null);
        return;
      }

      // Legacy pre-E2EE file thumbnail
      if (
        entry.encryptionVersion !== 'e2ee-v1' &&
        entry.encryptionVersion !== 'e2ee-v2' &&
        entry.encryptionVersion !== 'e2ee-v3'
      ) {
        if (!isOnline) {
          setThumbObjUrl(null);
          return;
        }
        setImgStage('thumb');
        const legacyUrl = `/api/files/thumbnail?deviceId=${encodeURIComponent(deviceId)}&volumeKey=${encodeURIComponent(entry.volumeKey)}&path=${encodeURIComponent(entry.relativePath)}`;
        setThumbObjUrl(legacyUrl);
        return;
      }

      if (!vrk || !entry.entryId) {
        setThumbObjUrl(null);
        return;
      }

      setImgStage('thumb');
      const thumbCacheKey = `${deviceId}:${entry.volumeKey}:${entry.entryId}:${entry.modifiedAt || ''}`;
      getCachedThumbnail(thumbCacheKey)
        .then(async (cachedBlob) => {
          if (cachedBlob) {
            createdUrl = URL.createObjectURL(cachedBlob);
            if (!cancelled) setThumbObjUrl(createdUrl);
            return;
          }
          const qs = new URLSearchParams({
            deviceId,
            volumeKey: entry.volumeKey,
            entryId: entry.entryId!,
          });
          const r = await fetch(`/api/files/thumbnail?${qs.toString()}`, { credentials: 'include' });
          if (r.ok) {
            const d = await r.json();
            let encryptedThumbStr = d.encryptedThumb || '';
            if (d.provider === 'gdrive' && d.downloadUrl && d.accessToken) {
              const rawBytes = await downloadFromDriveDirect(
                d.downloadUrl,
                d.accessToken,
                Number(d.byteOffset || 0),
                Number(d.byteLength || 0)
              );
              encryptedThumbStr = new TextDecoder().decode(rawBytes);
            }
            if (!encryptedThumbStr) throw new Error('empty');
            const bytes = await decryptThumbnail(vrk, encryptedThumbStr, entry.entryId!);
            const blob = new Blob([new Uint8Array(bytes)], { type: 'image/jpeg' });
            await putCachedThumbnail(thumbCacheKey, blob);
            createdUrl = URL.createObjectURL(blob);
            if (!cancelled) setThumbObjUrl(createdUrl);
            return;
          }

          // On-demand local thumbnail generation for E2EE images missing a cached thumbnail
          if (
            r.status === 404 &&
            isImage &&
            entry.size <= 12 * 1024 * 1024 &&
            entry.wrappedFek &&
            (entry.encryptionVersion === 'e2ee-v2' || entry.encryptionVersion === 'e2ee-v3' || entry.streamHeader)
          ) {
            let cipherBytes: Uint8Array | null = null;
            let serverE2ee: string | null = null;
            let resolvedStreamHdr = '';
            const resolveRes = await fetch('/api/transfers/resolve-source', {
              method: 'POST',
              credentials: 'include',
              headers: { 'Content-Type': 'application/json' },
              body: JSON.stringify({
                deviceId,
                volumeKey: entry.volumeKey,
                fileId: entry.entryId!,
              }),
            }).catch(() => null);
            if (resolveRes && resolveRes.ok) {
              const src = await resolveRes.json().catch(() => null);
              if (src?.mode === 'gdrive_direct' && src.downloadUrl && src.accessToken) {
                cipherBytes = await downloadFromDriveDirect(src.downloadUrl, src.accessToken).catch(() => null);
                serverE2ee = src.encryptionVersion || entry.encryptionVersion || null;
                resolvedStreamHdr = src.streamHeader || '';
              } else if (src?.mode === 's3_direct' && src.presignedUrl) {
                const s3Resp = await fetch(src.presignedUrl).catch(() => null);
                if (s3Resp && s3Resp.ok) {
                  cipherBytes = new Uint8Array(await s3Resp.arrayBuffer());
                  serverE2ee = src.encryptionVersion || entry.encryptionVersion || null;
                  resolvedStreamHdr = src.streamHeader || '';
                }
              }
            }
            if (!cipherBytes) {
              const dlQs = new URLSearchParams({
                deviceId,
                volumeKey: entry.volumeKey,
                fileId: entry.entryId!,
              });
              const dlResp = await fetch(`/api/transfers/download?${dlQs.toString()}`, { credentials: 'include' });
              if (!dlResp.ok) throw new Error('no image');
              cipherBytes = new Uint8Array(await dlResp.arrayBuffer());
              serverE2ee = dlResp.headers.get('X-Cloudora-E2EE');
              resolvedStreamHdr = dlResp.headers.get('X-Cloudora-Stream-Header') || '';
            }
            const keyVer = entry.keyVersion || 1;
            let fek: Uint8Array;
            if (entry.vaultId && entry.keyWrapNonce && userId) {
              const vkVer = entry.vaultKeyVersion || keyVer;
              const vk = getVaultKeyById(entry.vaultId, vkVer);
              if (!vk) throw new Error('Vault key locked');
              try {
                fek = await unwrapFekWithVaultKey({
                  vaultKey: vk,
                  wrappedFileKey: entry.wrappedFek,
                  keyWrapNonce: entry.keyWrapNonce,
                  userId,
                  vaultId: entry.vaultId,
                  fileId: entry.entryId!,
                  keyVersion: vkVer,
                  encryptionVersion: entry.encryptionVersion || E2EE_VERSION_V3,
                });
              } finally {
                zeroizeBytes(vk);
              }
            } else {
              fek = await unwrapFileKey(vrk, entry.wrappedFek, entry.entryId!, keyVer);
            }
            const parts: BlobPart[] = [];
            const useV2Decrypt =
              serverE2ee === 'e2ee-v2' ||
              ((serverE2ee === 'e2ee-v3' || (!serverE2ee && entry.encryptionVersion === 'e2ee-v3')) && !(entry.streamHeader || resolvedStreamHdr)) ||
              (entry.encryptionVersion === 'e2ee-v2' && serverE2ee !== 'e2ee-v3');
            if (useV2Decrypt) {
              const maxV2 = V2_PLAIN_CHUNK_SIZE + V2_OVERHEAD_BYTES;
              for (let off = 0, idx = 0; off < cipherBytes.length; off += maxV2, idx++) {
                const pt = await decryptV2Chunk(fek, entry.entryId!, keyVer, idx, cipherBytes.subarray(off, Math.min(cipherBytes.length, off + maxV2)));
                parts.push(new Uint8Array(pt));
              }
            } else {
              const sHdr = entry.streamHeader || resolvedStreamHdr || '';
              const stream = await createDecryptStream(fek, sHdr, entry.entryId!, keyVer);
              const maxC = PLAIN_CHUNK_SIZE + SECRETSTREAM_ABYTES;
              for (let off = 0, idx = 0; off < cipherBytes.length; off += maxC, idx++) {
                const slice = cipherBytes.subarray(off, Math.min(cipherBytes.length, off + maxC));
                const { plaintext } = stream.decryptChunk(slice, idx);
                parts.push(new Uint8Array(plaintext));
              }
              if (!stream.isFinalized()) throw new Error('truncated');
            }
            const imgBlob = new Blob(parts, { type: 'image/*' });
            const bmp = await createImageBitmap(imgBlob);
            const ratio = Math.min(1, 240 / Math.max(bmp.width, bmp.height));
            const canvas = document.createElement('canvas');
            canvas.width = Math.max(1, Math.round(bmp.width * ratio));
            canvas.height = Math.max(1, Math.round(bmp.height * ratio));
            const ctx = canvas.getContext('2d');
            if (!ctx) throw new Error('no canvas');
            ctx.drawImage(bmp, 0, 0, canvas.width, canvas.height);
            bmp.close();
            const thumbBlob = await new Promise<Blob | null>((res) => canvas.toBlob(res, 'image/jpeg', 0.72));
            if (!thumbBlob) throw new Error('no blob');
            await putCachedThumbnail(thumbCacheKey, thumbBlob);
            createdUrl = URL.createObjectURL(thumbBlob);
            if (!cancelled) setThumbObjUrl(createdUrl);

            const thumbBytes = new Uint8Array(await thumbBlob.arrayBuffer());
            const encryptedThumb = await encryptThumbnail(vrk, thumbBytes, entry.entryId!);
            fetch('/api/files/thumbnail', {
              method: 'POST',
              credentials: 'include',
              headers: { 'Content-Type': 'application/json' },
              body: JSON.stringify({
                deviceId,
                volumeKey: entry.volumeKey,
                entryId: entry.entryId,
                encryptedThumb,
              }),
            }).catch(() => {});
            return;
          }

          throw new Error('no thumb');
        })
        .catch(() => {
          if (!cancelled) setImgStage('failed');
        });
      return () => {
        cancelled = true;
        if (createdUrl) URL.revokeObjectURL(createdUrl);
      };
    }, [
      deviceId,
      entry.volumeKey,
      entry.entryId,
      entry.relativePath,
      entry.encryptionVersion,
      entry.size,
      entry.wrappedFek,
      entry.streamHeader,
      entry.keyVersion,
      isMedia,
      isImage,
      isOnline,
      vrk,
    ]);

    return (
      <article className={`c-file-card ${selected ? 'is-selected' : ''}`}>
        <div
          className="c-file-card__thumb"
          onClick={() => onOpen(entry)}
          role="button"
          tabIndex={0}
          aria-label={`Open ${entry.name}`}
          onKeyDown={(ev) => {
            if (ev.key === 'Enter' || ev.key === ' ') {
              ev.preventDefault();
              onOpen(entry);
            }
          }}
        >
          <input
            type="checkbox"
            checked={selected}
            aria-label={`Select ${entry.name}`}
            onClick={(ev) => ev.stopPropagation()}
            onChange={(ev) => onToggleSelect(entry.relativePath, ev.target.checked)}
            style={{
              position: 'absolute',
              top: 10,
              left: 10,
              zIndex: 5,
              width: 18,
              height: 18,
              accentColor: 'var(--accent)',
              cursor: 'pointer',
            }}
          />

          {isMedia && thumbObjUrl && imgStage !== 'failed' ? (
            <img
              src={thumbObjUrl}
              alt={entry.name}
              width={240}
              height={180}
              loading="lazy"
              decoding="async"
              sizes="(max-width: 600px) 160px, 240px"
              onError={() => setImgStage('failed')}
            />
          ) : (
            <EntryTypeIcon entry={entry} size={42} />
          )}
          {entry.encryptionVersion === 'e2ee-v1' && (
            <span
              title="End-to-End Encrypted"
              style={{
                position: 'absolute',
                top: 10,
                right: 10,
                zIndex: 5,
                background: 'rgba(12, 10, 20, 0.72)',
                borderRadius: 6,
                padding: '3px 5px',
                display: 'inline-flex',
                alignItems: 'center',
                color: '#34D399',
              }}
            >
              <Lock size={11} strokeWidth={2} />
            </span>
          )}

          {isVideo && (
            <>
              <div
                style={{
                  position: 'absolute',
                  width: 42,
                  height: 42,
                  borderRadius: 'var(--radius-pill)',
                  background: 'rgba(12, 10, 20, 0.72)',
                  border: '1px solid rgba(255,255,255,0.2)',
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                  pointerEvents: 'none',
                }}
              >
                <Play size={18} strokeWidth={1.75} color="var(--on-accent)" fill="var(--on-accent)" />
              </div>
              <span
                style={{
                  position: 'absolute',
                  top: 10,
                  right: 10,
                  padding: '2px 8px',
                  borderRadius: 'var(--radius-pill)',
                  background: 'rgba(12, 10, 20, 0.78)',
                  color: 'var(--on-accent)',
                  fontSize: '11px',
                  fontWeight: 600,
                }}
              >
                VIDEO
              </span>
            </>
          )}

          {(entry.pinnedImportant || entry.inDrive) && !entry.isDir && (
            <span
              title={entry.pinnedImportant ? 'Pinned Important (Protected in Google Drive)' : 'Cached in Google Drive'}
              style={{
                position: 'absolute',
                top: 10,
                left: 10,
                zIndex: 5,
                background: entry.pinnedImportant ? 'rgba(16, 185, 129, 0.88)' : 'rgba(59, 130, 246, 0.85)',
                color: '#fff',
                borderRadius: 6,
                padding: '3px 6px',
                fontSize: '10px',
                fontWeight: 700,
                display: 'inline-flex',
                alignItems: 'center',
                gap: 4,
              }}
            >
              {entry.pinnedImportant ? <ShieldCheck size={11} /> : <Cloud size={11} />}
              <span>{entry.pinnedImportant ? 'Important' : 'Drive'}</span>
            </span>
          )}

          {(isOnline || entry.available) && (
            <div
              className="c-file-card__hover-actions"
              onClick={(ev) => ev.stopPropagation()}
            >
              {!entry.isDir && (
                <>
                  <button
                    type="button"
                    aria-label="Preview"
                    title="Preview"
                    onClick={() => onOpen(entry)}
                    style={hoverIconBtnStyle}
                  >
                    <Eye size={14} strokeWidth={1.75} />
                  </button>
                  <button
                    type="button"
                    aria-label="Download"
                    title="Decrypt & Download"
                    onClick={() => onDownload(entry)}
                    style={hoverIconBtnStyle}
                  >
                    <Download size={14} strokeWidth={1.75} />
                  </button>
                  <button
                    type="button"
                    aria-label="Share"
                    title="Share"
                    onClick={() => onShare(entry)}
                    style={hoverIconBtnStyle}
                  >
                    <Share2 size={14} strokeWidth={1.75} />
                  </button>
                </>
              )}
              <button
                type="button"
                aria-label="Rename"
                title="Rename"
                onClick={() => onRename(entry)}
                style={hoverIconBtnStyle}
              >
                <Pencil size={14} strokeWidth={1.75} />
              </button>
              <button
                type="button"
                aria-label="Move"
                title="Move"
                onClick={() => onMove(entry)}
                style={hoverIconBtnStyle}
              >
                <Move size={14} strokeWidth={1.75} />
              </button>
              <button
                type="button"
                aria-label="Delete"
                title="Delete"
                onClick={() => onDelete(entry)}
                style={{ ...hoverIconBtnStyle, color: 'var(--danger)' }}
              >
                <Trash2 size={14} strokeWidth={1.75} />
              </button>
            </div>
          )}
        </div>

        <div className="c-file-card__body">
          <div
            style={{ minWidth: 0, flex: 1, cursor: 'pointer' }}
            onClick={() => onOpen(entry)}
          >
            <div
              style={{
                fontWeight: 600,
                fontSize: 'var(--text-sm)',
                overflow: 'hidden',
                textOverflow: 'ellipsis',
                whiteSpace: 'nowrap',
              }}
              title={entry.name}
            >
              {entry.name}
            </div>
            <div className="tabular-nums" style={{ fontSize: 'var(--text-xs)', color: 'var(--muted)' }}>
              {entry.isDir ? 'Folder' : formatBytes(entry.size)}
            </div>
          </div>

          {(entry.pinnedImportant || entry.inDrive) && !entry.isDir && (
            <span
              title={entry.pinnedImportant ? 'Pinned Important (Protected in Google Drive)' : 'Cached in Google Drive'}
              style={{
                position: 'absolute',
                top: 10,
                left: 10,
                zIndex: 5,
                background: entry.pinnedImportant ? 'rgba(16, 185, 129, 0.88)' : 'rgba(59, 130, 246, 0.85)',
                color: '#fff',
                borderRadius: 6,
                padding: '3px 6px',
                fontSize: '10px',
                fontWeight: 700,
                display: 'inline-flex',
                alignItems: 'center',
                gap: 4,
              }}
            >
              {entry.pinnedImportant ? <ShieldCheck size={11} /> : <Cloud size={11} />}
              <span>{entry.pinnedImportant ? 'Important' : 'Drive'}</span>
            </span>
          )}

          {(isOnline || entry.available) && (
            <button
              type="button"
              aria-label={`Actions for ${entry.name}`}
              onClick={() => onOpenMenu(entry)}
              className="c-icon-btn c-icon-btn--ghost"
              style={{ width: 32, height: 32 }}
            >
              <MoreHorizontal size={16} strokeWidth={1.75} />
            </button>
          )}
        </div>
      </article>
    );
  }
);

const hoverIconBtnStyle: React.CSSProperties = {
  width: 28,
  height: 28,
  borderRadius: 8,
  border: 'none',
  background: 'rgba(255,255,255,0.08)',
  color: 'var(--on-accent)',
  display: 'inline-flex',
  alignItems: 'center',
  justifyContent: 'center',
  cursor: 'pointer',
};
