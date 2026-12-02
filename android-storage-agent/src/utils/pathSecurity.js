import fs from 'fs';
import path from 'path';

export class UnsafePathError extends Error {
  constructor(message) {
    super(message);
    this.name = 'UnsafePathError';
    this.code = 'UNSAFE_PATH';
  }
}

const UNSAFE_NAME_CHARS = /[\/\\\x00-\x1f<>:"|?*]/g;
const RESERVED_NAMES = new Set([
  'con', 'prn', 'aux', 'nul',
  ...Array.from({ length: 9 }, (_, i) => `com${i + 1}`),
  ...Array.from({ length: 9 }, (_, i) => `lpt${i + 1}`),
]);

export function normalizeRelativePath(relPath = '') {
  if (typeof relPath !== 'string') {
    throw new UnsafePathError('Path must be a string');
  }
  if (relPath.includes('\0')) {
    throw new UnsafePathError('Null byte in path');
  }
  const forward = relPath.replace(/\\/g, '/').replace(/^\/+/, '');
  const parts = [];
  for (const seg of forward.split('/')) {
    if (seg === '' || seg === '.') continue;
    if (seg === '..') {
      throw new UnsafePathError('Path traversal segment ".." is forbidden');
    }
    parts.push(seg);
  }
  return parts.join('/');
}

/**
 * Resolves a relative path inside rootDir and verifies canonical containment
 * via fs.realpathSync so symlinks and '..' can never escape rootDir.
 */
export function safeResolveInside(rootDir, relPath = '', { mustExist = false } = {}) {
  const cleaned = normalizeRelativePath(relPath);
  const rootReal = fs.realpathSync(rootDir);
  const candidate = cleaned ? path.join(rootReal, cleaned) : rootReal;

  if (fs.existsSync(candidate)) {
    const stat = fs.lstatSync(candidate);
    if (stat.isSymbolicLink()) {
      throw new UnsafePathError('Symbolic links are not permitted');
    }
    const resolved = fs.realpathSync(candidate);
    if (resolved !== rootReal && !resolved.startsWith(rootReal + path.sep)) {
      throw new UnsafePathError('Resolved path escapes storage root');
    }
    return { absPath: resolved, relPath: cleaned };
  }

  if (mustExist) {
    const err = new Error(`Path does not exist: ${cleaned || '/'}`);
    err.code = 'ENOENT';
    throw err;
  }

  // Verify parent directory canonical containment for new files/folders
  const parentDir = path.dirname(candidate);
  if (fs.existsSync(parentDir)) {
    const parentReal = fs.realpathSync(parentDir);
    if (parentReal !== rootReal && !parentReal.startsWith(rootReal + path.sep)) {
      throw new UnsafePathError('Parent path escapes storage root');
    }
  }
  return { absPath: candidate, relPath: cleaned };
}

export function sanitizeName(name, fallback = 'untitled') {
  if (!name || typeof name !== 'string') return fallback;
  let clean = name.normalize('NFC').trim().replace(UNSAFE_NAME_CHARS, '_').replace(/^[ .]+|[ .]+$/g, '');
  if (!clean || clean === '.' || clean === '..') return fallback;
  if (RESERVED_NAMES.has(clean.toLowerCase())) {
    clean = `_${clean}`;
  }
  if (clean.length > 200) {
    const ext = path.extname(clean);
    const base = path.basename(clean, ext);
    clean = base.slice(0, Math.max(1, 200 - ext.length)) + ext;
  }
  return clean;
}

export function uniqueDestination(dirAbsPath, desiredName) {
  let candidate = desiredName;
  if (!fs.existsSync(path.join(dirAbsPath, candidate))) {
    return candidate;
  }
  const ext = path.extname(desiredName);
  const base = path.basename(desiredName, ext);
  let counter = 1;
  while (counter < 10000) {
    candidate = `${base} (${counter})${ext}`;
    if (!fs.existsSync(path.join(dirAbsPath, candidate))) {
      return candidate;
    }
    counter += 1;
  }
  return `${base}-${Date.now()}${ext}`;
}

export function encodeBinaryFrame(headerObj, chunkBuffer) {
  const headerBuf = Buffer.from(JSON.stringify(headerObj), 'utf8');
  const lenBuf = Buffer.allocUnsafe(4);
  lenBuf.writeUInt32BE(headerBuf.length, 0);
  return Buffer.concat([lenBuf, headerBuf, chunkBuffer]);
}

export function decodeBinaryFrame(rawBuffer) {
  if (!Buffer.isBuffer(rawBuffer) || rawBuffer.length < 4) {
    throw new Error('Malformed binary frame');
  }
  const headerLen = rawBuffer.readUInt32BE(0);
  if (headerLen <= 0 || 4 + headerLen > rawBuffer.length) {
    throw new Error('Invalid binary frame header length');
  }
  const header = JSON.parse(rawBuffer.subarray(4, 4 + headerLen).toString('utf8'));
  const payload = rawBuffer.subarray(4 + headerLen);
  return { header, payload };
}
