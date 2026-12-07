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
  encryptionVersion?: 'e2ee-v1' | 'e2ee-v2' | 'e2ee-v3' | 'legacy';
  keyVersion?: number;
  vaultKeyVersion?: number;
  wrappedFek?: string | null;
  keyWrapNonce?: string | null;
  vaultId?: string | null;
  frameSize?: number | null;
  integrityHash?: string | null;
  streamHeader?: string | null;
  encryptedMeta?: string | null;
  pinnedImportant?: boolean;
  onAgent?: boolean;
  inDrive?: boolean;
  driveFileId?: string | null;
  driveAccountId?: string | null;
  driveHeadId?: string | null;
  thumbInDrive?: boolean;
}

export interface KdfParameters {
  alg: 'argon2id13';
  opsLimit: number;
  memLimit: number;
  saltBytes: number;
}

export interface VaultKeyMetadataDto {
  vaultId: string;
  vaultType: string;
  keyVersion: number;
  arkVersion: number;
  wrappedVaultKey: string;
  wrappingNonce: string;
  status: 'active' | 'rotating' | 'revoked';
  createdAt: string;
  revokedAt?: string | null;
}

export interface RecoveryBackupMetadataDto {
  method: 'recovery_secret' | 'password';
  arkVersion: number;
  encryptedArkBackup: string;
  recoveryNonce: string;
  recoverySalt?: string | null;
  kdfParameters?: KdfParameters | null;
  updatedAt?: string;
}

export interface EnrolledDeviceMetadataDto {
  deviceId: string;
  deviceName: string;
  platform: string;
  boxPublicKey?: string;
  signPublicKey?: string;
  rsaPublicKey?: string | null;
  keyWrapAlgorithm?: string;
  fingerprint: string;
  hardwareSecurityLevel: string;
  enrollmentStatus: 'enrolled' | 'pending_approval' | 'revoked';
  arkVersion: number;
  hasEnvelope?: boolean;
  encryptedKeyEnvelope?: string | null;
  lastAuthorizedAt?: string;
  createdAt?: string;
  revokedAt?: string | null;
}

export interface SecurityEventDto {
  id: string;
  eventType: string;
  deviceId?: string | null;
  details: Record<string, unknown>;
  createdAt: string;
}

export interface MasterRsaEnvelopeDto {
  rsaWrappedKeyB64: string;
  payloadIvB64: string;
  payloadCipherB64: string;
}

export interface MasterLockDto {
  masterRsaPublicKey: string;
  encryptedMasterRsaPriv: string;
  masterRsaPrivNonce: string;
  masterRsaPrivSalt: string;
  kdfParameters: KdfParameters | null;
  masterEncryptedRoot: MasterRsaEnvelopeDto;
  arkVersion: number;
  vrkVersion: number;
  updatedAt?: string;
}

export interface EncryptionMetadataResponse {
  initialized: boolean;
  arkVersion: number;
  encryptionFormat: string;
  recoveryBackups: RecoveryBackupMetadataDto[];
  hasLegacyRecovery: boolean;
  masterLock?: MasterLockDto | null;
  vaults: VaultKeyMetadataDto[];
  devices: EnrolledDeviceMetadataDto[];
  stats: {
    totalFiles: number;
    v3EncryptedFiles: number;
    legacyFiles: number;
    activeVaults: number;
  };
  securityEvents: SecurityEventDto[];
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
