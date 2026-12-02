import { execFileSync } from 'child_process';
import fs from 'fs';
import path from 'path';
import {
  safeResolveInside,
  sanitizeName,
  uniqueDestination,
  UnsafePathError,
} from '../utils/pathSecurity.js';

const TMP_DIR_NAME = '.pocketcloud-tmp';

const EXT_CATEGORY = {
  '.png': 'image', '.jpg': 'image', '.jpeg': 'image', '.gif': 'image', '.webp': 'image', '.svg': 'image', '.bmp': 'image',
  '.mp4': 'video', '.mkv': 'video', '.mov': 'video', '.avi': 'video', '.webm': 'video', '.3gp': 'video',
  '.mp3': 'audio', '.wav': 'audio', '.flac': 'audio', '.m4a': 'audio', '.ogg': 'audio',
  '.pdf': 'pdf',
  '.txt': 'text', '.md': 'text', '.csv': 'text', '.json': 'text', '.log': 'text', '.xml': 'text', '.js': 'text', '.ts': 'text', '.py': 'text',
  '.doc': 'document', '.docx': 'document', '.xls': 'document', '.xlsx': 'document', '.ppt': 'document', '.pptx': 'document',
  '.zip': 'archive', '.rar': 'archive', '.7z': 'archive', '.tar': 'archive', '.gz': 'archive',
};

export function getMimeCategory(name, isDir) {
  if (isDir) return 'folder';
  const ext = path.extname(name).toLowerCase();
  return EXT_CATEGORY[ext] || 'file';
}

export function getStatFs(targetPath) {
  try {
    if (typeof fs.statfsSync === 'function') {
      const s = fs.statfsSync(targetPath);
      const bsize = Number(s.bsize || 4096);
      const totalBytes = Number(s.blocks) * bsize;
      const availableBytes = Number(s.bavail) * bsize;
      const freeBytes = Number(s.bfree) * bsize;
      const usedBytes = Math.max(0, totalBytes - freeBytes);
      return { totalBytes, usedBytes, availableBytes };
    }
  } catch {
    // fallback to df -k below
  }

  try {
    const out = execFileSync('df', ['-k', targetPath], { encoding: 'utf8', timeout: 3000 });
    const lines = out.trim().split(/\r?\n/);
    if (lines.length >= 2) {
      const cols = lines[lines.length - 1].trim().split(/\s+/);
      const totalKb = parseInt(cols[1], 10);
      const usedKb = parseInt(cols[2], 10);
      const availKb = parseInt(cols[3], 10);
      if (Number.isFinite(totalKb) && Number.isFinite(availKb)) {
        return {
          totalBytes: totalKb * 1024,
          usedBytes: Math.max(0, (Number.isFinite(usedKb) ? usedKb : totalKb - availKb) * 1024),
          availableBytes: availKb * 1024,
        };
      }
    }
  } catch {
    // ignore
  }
  return { totalBytes: 0, usedBytes: 0, availableBytes: 0 };
}

export function probeDirectoryPermissions(dirPath) {
  let readable = false;
  let writable = false;
  let error = null;

  try {
    fs.readdirSync(dirPath);
    readable = true;
  } catch (err) {
    error = err.code || err.message;
    return { readable: false, writable: false, error };
  }

  const probeFile = path.join(dirPath, `.pocketcloud_probe_${process.pid}`);
  try {
    fs.writeFileSync(probeFile, 'ok');
    fs.unlinkSync(probeFile);
    writable = true;
  } catch (err) {
    error = err.code || err.message;
    writable = false;
  }

  return { readable, writable, error };
}

export class FsVolumeAdapter {
  constructor({ volumeKey, label, adapterType }) {
    this.volumeKey = volumeKey;
    this.label = label;
    this.adapterType = adapterType;
  }

  resolveRoot() {
    throw new Error('resolveRoot() must be implemented by subclass');
  }

  getStatus() {
    throw new Error('getStatus() must be implemented by subclass');
  }

  getTempDir() {
    const root = this.resolveRoot();
    if (!root) throw new Error(`${this.label} is not mounted`);
    const tmp = path.join(root, TMP_DIR_NAME);
    if (!fs.existsSync(tmp)) {
      fs.mkdirSync(tmp, { recursive: true });
    }
    return tmp;
  }

  listFiles(relPath = '', { search = '', sortBy = 'name', sortOrder = 'asc', page = 1, pageSize = 100 } = {}) {
    const root = this.resolveRoot();
    if (!root) {
      const err = new Error(`${this.label} is not mounted or accessible`);
      err.code = 'VOLUME_UNAVAILABLE';
      throw err;
    }

    const { absPath, relPath: cleanRel } = safeResolveInside(root, relPath, { mustExist: true });
    const stat = fs.lstatSync(absPath);
    if (!stat.isDirectory()) {
      const err = new Error('Target path is not a directory');
      err.code = 'ENOTDIR';
      throw err;
    }

    const dirents = fs.readdirSync(absPath, { withFileTypes: true });
    const searchLower = typeof search === 'string' ? search.trim().toLowerCase() : '';
    const items = [];

    for (const d of dirents) {
      if (d.name === TMP_DIR_NAME || d.name.startsWith('.pocketcloud_probe_')) continue;
      if (d.isSymbolicLink()) continue; // never expose or follow symlinks
      if (searchLower && !d.name.toLowerCase().includes(searchLower)) continue;

      const full = path.join(absPath, d.name);
      let st;
      try {
        st = fs.lstatSync(full);
      } catch {
        continue;
      }

      const isDir = st.isDirectory();
      const entryRel = cleanRel ? `${cleanRel}/${d.name}` : d.name;
      items.push({
        name: d.name,
        relativePath: entryRel,
        volumeKey: this.volumeKey,
        isDir,
        size: isDir ? 0 : st.size,
        modifiedAt: st.mtime.toISOString(),
        mimeCategory: getMimeCategory(d.name, isDir),
        available: true,
      });
    }

    const dirWeight = (e) => (e.isDir ? 0 : 1);
    const mult = sortOrder === 'desc' ? -1 : 1;
    items.sort((a, b) => {
      if (dirWeight(a) !== dirWeight(b)) return dirWeight(a) - dirWeight(b);
      if (sortBy === 'size') return (a.size - b.size) * mult;
      if (sortBy === 'modifiedAt') return (new Date(a.modifiedAt) - new Date(b.modifiedAt)) * mult;
      if (sortBy === 'type') return a.mimeCategory.localeCompare(b.mimeCategory) * mult;
      return a.name.localeCompare(b.name, undefined, { sensitivity: 'base' }) * mult;
    });

    const totalCount = items.length;
    const safePage = Math.max(1, Number(page) || 1);
    const safePageSize = Math.min(500, Math.max(1, Number(pageSize) || 100));
    const start = (safePage - 1) * safePageSize;
    const paged = items.slice(start, start + safePageSize);

    return {
      volumeKey: this.volumeKey,
      path: cleanRel,
      entries: paged,
      totalCount,
      page: safePage,
      pageSize: safePageSize,
    };
  }

  createFolder(parentRelPath = '', rawName) {
    const root = this.resolveRoot();
    if (!root) throw new Error(`${this.label} is not mounted`);
    const { absPath: parentAbs, relPath: cleanParent } = safeResolveInside(root, parentRelPath, { mustExist: true });
    const cleanName = sanitizeName(rawName, 'New Folder');
    const finalName = uniqueDestination(parentAbs, cleanName);
    const targetAbs = path.join(parentAbs, finalName);
    fs.mkdirSync(targetAbs, { recursive: false });
    return {
      name: finalName,
      relativePath: cleanParent ? `${cleanParent}/${finalName}` : finalName,
      volumeKey: this.volumeKey,
    };
  }

  renameEntry(relPath, rawNewName) {
    const root = this.resolveRoot();
    if (!root) throw new Error(`${this.label} is not mounted`);
    const { absPath, relPath: cleanRel } = safeResolveInside(root, relPath, { mustExist: true });
    if (!cleanRel) throw new UnsafePathError('Cannot rename volume root');
    const parentAbs = path.dirname(absPath);
    const parentRel = cleanRel.includes('/') ? cleanRel.slice(0, cleanRel.lastIndexOf('/')) : '';
    const cleanName = sanitizeName(rawNewName);
    const finalName = uniqueDestination(parentAbs, cleanName);
    const targetAbs = path.join(parentAbs, finalName);
    fs.renameSync(absPath, targetAbs);
    return {
      oldPath: cleanRel,
      newPath: parentRel ? `${parentRel}/${finalName}` : finalName,
      name: finalName,
    };
  }

  moveEntry(sourceRelPath, targetDirRelPath = '') {
    const root = this.resolveRoot();
    if (!root) throw new Error(`${this.label} is not mounted`);
    const { absPath: srcAbs, relPath: cleanSrc } = safeResolveInside(root, sourceRelPath, { mustExist: true });
    if (!cleanSrc) throw new UnsafePathError('Cannot move volume root');
    const { absPath: dstDirAbs, relPath: cleanDstDir } = safeResolveInside(root, targetDirRelPath, { mustExist: true });
    if (!fs.lstatSync(dstDirAbs).isDirectory()) {
      throw new Error('Destination is not a directory');
    }
    if (dstDirAbs === srcAbs || dstDirAbs.startsWith(srcAbs + path.sep)) {
      throw new UnsafePathError('Cannot move a folder into itself');
    }
    const baseName = path.basename(srcAbs);
    const finalName = uniqueDestination(dstDirAbs, baseName);
    const dstAbs = path.join(dstDirAbs, finalName);
    fs.renameSync(srcAbs, dstAbs);
    return {
      oldPath: cleanSrc,
      newPath: cleanDstDir ? `${cleanDstDir}/${finalName}` : finalName,
      name: finalName,
    };
  }

  deleteEntry(relPath) {
    const root = this.resolveRoot();
    if (!root) throw new Error(`${this.label} is not mounted`);
    const { absPath, relPath: cleanRel } = safeResolveInside(root, relPath, { mustExist: true });
    if (!cleanRel) throw new UnsafePathError('Cannot delete volume root');
    const st = fs.lstatSync(absPath);
    if (st.isDirectory()) {
      fs.rmSync(absPath, { recursive: true, force: false });
    } else {
      fs.unlinkSync(absPath);
    }
    return { deletedPath: cleanRel };
  }
}
