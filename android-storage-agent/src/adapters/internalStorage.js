import fs from 'fs';
import { FsVolumeAdapter, getStatFs, probeDirectoryPermissions } from './fsVolumeBase.js';

export class InternalStorageAdapter extends FsVolumeAdapter {
  constructor(rootPath) {
    super({
      volumeKey: 'internal',
      label: 'Internal Storage',
      adapterType: 'termux_fs',
    });
    this.rootPath = rootPath;
  }

  resolveRoot() {
    if (!this.rootPath) return null;
    if (!fs.existsSync(this.rootPath)) {
      try {
        fs.mkdirSync(this.rootPath, { recursive: true });
      } catch {
        return null;
      }
    }
    return this.rootPath;
  }

  getStatus() {
    const root = this.resolveRoot();
    if (!root) {
      return {
        volumeKey: this.volumeKey,
        label: this.label,
        mountPath: this.rootPath,
        status: 'permission_required',
        readable: false,
        writable: false,
        totalBytes: 0,
        usedBytes: 0,
        availableBytes: 0,
        adapterType: this.adapterType,
        details: {
          message: 'Run termux-setup-storage or grant storage permission to Termux.',
        },
      };
    }

    const perms = probeDirectoryPermissions(root);
    const stats = perms.readable ? getStatFs(root) : { totalBytes: 0, usedBytes: 0, availableBytes: 0 };

    let status = 'error';
    if (perms.writable) status = 'writable';
    else if (perms.readable) status = 'readable';
    else status = 'permission_required';

    return {
      volumeKey: this.volumeKey,
      label: this.label,
      mountPath: root,
      status,
      readable: perms.readable,
      writable: perms.writable,
      totalBytes: stats.totalBytes,
      usedBytes: stats.usedBytes,
      availableBytes: stats.availableBytes,
      adapterType: this.adapterType,
      details: perms.error ? { error: perms.error } : { healthy: true },
    };
  }
}
