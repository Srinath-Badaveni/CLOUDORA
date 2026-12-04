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

export interface DeviceKeyPublic {
  deviceId: string;
  deviceName: string;
  deviceType: string;
  boxPublicKey: string;
  signPublicKey: string;
  fingerprint: string;
  status: 'trusted' | 'pending_approval' | 'revoked';
  keyVersion: number;
  approvedBy: string | null;
  createdAt: string;
  revokedAt: string | null;
}

export interface FileEntry {
  entryId?: string;
  parentId?: string;
  name: string;
  relativePath: string;
  volumeKey: 'internal' | 'microsd';
  isDir: boolean;
  size: number;
  modifiedAt: string;
  mimeCategory: string;
  available: boolean;
  encryptionVersion?: 'e2ee-v1' | 'e2ee-v2' | 'legacy';
  keyVersion?: number;
  wrappedFek?: string | null;
  streamHeader?: string | null;
  encryptedMeta?: string | null;
}

export interface TransferRecord {
  id: string;
  device_id: string;
  volume_key: 'internal' | 'microsd';
  direction: 'upload' | 'download';
  file_id?: string;
  file_name?: string;
  relative_path?: string;
  encryption_version?: string;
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
  file_id?: string | null;
  encrypted_share_meta?: string | null;
  encryption_version?: string;
  relative_path?: string;
  file_name?: string;
  download_count?: number;
  max_downloads?: number;
  expires_at: string | null;
  revoked_at: string | null;
  created_at: string;
}
