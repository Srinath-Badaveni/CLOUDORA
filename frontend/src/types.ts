export interface User {
  id: string;
  email: string;
  displayName: string;
  role: 'owner' | 'user' | 'viewer';
  totpEnabled?: boolean;
}

export interface StorageVolume {
  volumeKey: 'internal' | 'microsd';
  label: string;
  mountPath: string | null;
  status: 'mounted' | 'writable' | 'readable' | 'unmounted' | 'permission_required' | 'error';
  writable: boolean;
  readable: boolean;
  totalBytes: number;
  usedBytes: number;
  availableBytes: number;
  adapterType: 'termux_fs' | 'android_saf';
  details: Record<string, unknown> | null;
  updatedAt?: string;
}

export interface Device {
  id: string;
  deviceName: string;
  status: 'online' | 'offline' | 'revoked';
  agentVersion: string | null;
  lastSeenAt: string | null;
  lastSyncAt: string | null;
  createdAt: string;
  revokedAt: string | null;
  volumes: StorageVolume[];
}

export interface FileEntry {
  name: string;
  relativePath: string;
  volumeKey: 'internal' | 'microsd';
  isDir: boolean;
  size: number;
  modifiedAt: string;
  mimeCategory: string;
  available: boolean;
}

export interface TransferRecord {
  id: string;
  device_id: string;
  volume_key: 'internal' | 'microsd';
  direction: 'upload' | 'download';
  file_name: string;
  relative_path: string;
  total_size: number;
  bytes_transferred: number;
  sha256: string | null;
  status: string;
  error_message: string | null;
  created_at: string;
}

export interface ShareLink {
  token: string;
  device_id: string;
  volume_key: 'internal' | 'microsd';
  relative_path: string;
  file_name: string;
  expires_at: string | null;
  revoked_at: string | null;
  created_at: string;
}
