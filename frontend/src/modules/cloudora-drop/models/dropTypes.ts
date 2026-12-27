export type DropTransferState =
  | 'CREATED'
  | 'UPLOADING'
  | 'READY'
  | 'DOWNLOADING'
  | 'RECEIVED'
  | 'BACKUP_PENDING'
  | 'BACKED_UP'
  | 'COMPLETED'
  | 'PAUSED'
  | 'FAILED'
  | 'CANCELLED'
  | 'EXPIRED';

export type DropBackupTarget = 'GOOGLE_DRIVE' | 'GOOGLE_PHOTOS' | 'NONE';

export interface DropDeviceRecord {
  deviceId: string;
  deviceName: string;
  platform: string;
  publicKeyX25519B64: string;
  keyVersion: number;
  approved: boolean;
  revoked: boolean;
  lastSeenAtIso: string;
}

export interface DropFileItem {
  fileId: string;
  fileName: string;
  mimeType: string;
  plainSize: number;
  cipherSize: number;
  sha256: string;
  driveFileId: string;
  capturedAtMs: number;
  mediaKind: 'image' | 'video';
}

export interface DropTransferManifest {
  transferId: string;
  senderDeviceId: string;
  receiverDeviceId: string;
  createdAt: string;
  updatedAt: string;
  files: DropFileItem[];
  totalSize: number;
  encrypted: boolean;
  encryptionVersion: string;
  senderEphemeralPubB64: string;
  wrappedTransferKeyB64: string;
  checksum: string;
  uploadStatus: DropTransferState;
  downloadStatus: DropTransferState;
  backupStatus: DropTransferState;
  cleanupStatus: string;
  protocolVersion: number;
  revision: number;
  errorMessage?: string;
}

export interface DropConnectedGoogleAccount {
  id: string;
  email: string;
  label: string;
  enabled: boolean;
  status: string;
  freeUsableBytes: number;
  limitBytes: number;
}

export interface DropSettingsState {
  enabled: boolean;
  oauthClientId: string;
  selectedAccountId?: string;
  connectedEmail: string;
  destinationFolder: string;
  backupTarget: DropBackupTarget;
  autoCleanupAfterVerifiedBackup: boolean;
  dailyLimitBytes: number;
}

export const DROP_DEFAULT_DAILY_LIMIT_BYTES = 10 * 1024 * 1024 * 1024; // 10 GB/day
