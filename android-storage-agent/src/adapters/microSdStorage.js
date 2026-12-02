import fs from 'fs';
import path from 'path';
import { FsVolumeAdapter, getStatFs, probeDirectoryPermissions } from './fsVolumeBase.js';

// Android mounts removable SD cards under /storage/<XXXX-XXXX> or /storage/<UUID>
const VOLUME_UUID_RE = /^([0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}|[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12})$/;

export class MicroSdStorageAdapter extends FsVolumeAdapter {
  constructor({ configuredPath = '', safHelperUrl = '' } = {}) {
    super({
      volumeKey: 'microsd',
      label: 'Portable microSD',
      adapterType: safHelperUrl ? 'android_saf' : 'termux_fs',
    });
    this.configuredPath = configuredPath;
    this.safHelperUrl = safHelperUrl ? safHelperUrl.replace(/\/+$/, '') : '';
  }

  /**
   * Discovers mounted microSD card dynamically on every check so removal
   * and remounting are detected immediately.
   */
  discoverMountPoint() {
    if (this.configuredPath) {
      if (fs.existsSync(this.configuredPath)) {
        return { mountBase: path.dirname(this.configuredPath), pocketCloudDir: this.configuredPath, discovered: false };
      }
      // Also check if configuredPath IS the mount root itself
      return { mountBase: this.configuredPath, pocketCloudDir: path.join(this.configuredPath, 'PocketCloud'), discovered: false };
    }

    const storageDir = '/storage';
    if (!fs.existsSync(storageDir)) return null;

    try {
      const entries = fs.readdirSync(storageDir, { withFileTypes: true });
      for (const entry of entries) {
        if (VOLUME_UUID_RE.test(entry.name) && entry.isDirectory()) {
          const mountBase = path.join(storageDir, entry.name);
          return {
            mountBase,
            pocketCloudDir: path.join(mountBase, 'PocketCloud'),
            discovered: true,
            uuid: entry.name,
          };
        }
      }
    } catch {
      return null;
    }
    return null;
  }

  resolveRoot() {
    const info = this.discoverMountPoint();
    if (!info || !fs.existsSync(info.mountBase)) {
      return null;
    }
    if (!fs.existsSync(info.pocketCloudDir)) {
      try {
        fs.mkdirSync(info.pocketCloudDir, { recursive: true });
      } catch {
        // Might be read-only (Android 10 without SAF/All-Files); fall back to mountBase for read-only browsing if readable
        return info.mountBase;
      }
    }
    return info.pocketCloudDir;
  }

  async getStatusAsync() {
    // If an Android SAF Helper HTTP bridge is configured, query it first
    if (this.safHelperUrl) {
      try {
        const res = await fetch(`${this.safHelperUrl}/status`, { signal: AbortSignal.timeout(3000) });
        if (res.ok) {
          const saf = await res.json();
          return {
            volumeKey: this.volumeKey,
            label: this.label,
            mountPath: saf.uri || saf.mountPath || 'SAF DocumentTree',
            status: saf.writable ? 'writable' : saf.readable ? 'readable' : 'permission_required',
            readable: Boolean(saf.readable),
            writable: Boolean(saf.writable),
            totalBytes: Number(saf.totalBytes || 0),
            usedBytes: Number(saf.usedBytes || 0),
            availableBytes: Number(saf.availableBytes || 0),
            adapterType: 'android_saf',
            details: { safUriPersisted: Boolean(saf.persisted), message: saf.message || null },
          };
        }
      } catch (err) {
        // Fall through to filesystem probe and report SAF helper unreachable
        const fsStatus = this.getStatus();
        fsStatus.details = {
          ...(fsStatus.details || {}),
          safHelperError: `SAF helper unreachable: ${err.message}`,
        };
        return fsStatus;
      }
    }
    return this.getStatus();
  }

  getStatus() {
    const info = this.discoverMountPoint();
    if (!info || !fs.existsSync(info.mountBase)) {
      return {
        volumeKey: this.volumeKey,
        label: this.label,
        mountPath: this.configuredPath || null,
        status: 'unmounted',
        readable: false,
        writable: false,
        totalBytes: 0,
        usedBytes: 0,
        availableBytes: 0,
        adapterType: this.adapterType,
        details: {
          message: 'No microSD card detected. Insert SD card or configure MICROSD_STORAGE_PATH / SAF_HELPER_URL.',
        },
      };
    }

    const targetDir = fs.existsSync(info.pocketCloudDir) ? info.pocketCloudDir : info.mountBase;
    const perms = probeDirectoryPermissions(targetDir);

    // If PocketCloud folder doesn't exist yet, try creating it to test write permission
    if (!fs.existsSync(info.pocketCloudDir) && perms.readable) {
      try {
        fs.mkdirSync(info.pocketCloudDir, { recursive: true });
        const recheck = probeDirectoryPermissions(info.pocketCloudDir);
        perms.readable = recheck.readable;
        perms.writable = recheck.writable;
        perms.error = recheck.error;
      } catch (err) {
        perms.writable = false;
        perms.error = err.code || err.message;
      }
    }

    const stats = perms.readable ? getStatFs(info.mountBase) : { totalBytes: 0, usedBytes: 0, availableBytes: 0 };

    let status = 'error';
    if (perms.writable) status = 'writable';
    else if (perms.readable) status = 'permission_required';
    else status = 'permission_required';

    return {
      volumeKey: this.volumeKey,
      label: this.label,
      mountPath: targetDir,
      status,
      readable: perms.readable,
      writable: perms.writable,
      totalBytes: stats.totalBytes,
      usedBytes: stats.usedBytes,
      availableBytes: stats.availableBytes,
      adapterType: this.adapterType,
      details: {
        uuid: info.uuid || null,
        error: perms.error || null,
        message: !perms.writable
          ? 'microSD is not writable from Termux. Grant "All files access" to Termux in Android Settings or configure the SAF helper.'
          : 'Healthy',
      },
    };
  }
}
