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
  deviceId?: string;
  parentId?: string;
  name: string;
  relativePath: string;
  volumeKey: 'internal' | 'microsd';
  isDir: boolean;
  size: number;
  plainSize?: number;
  modifiedAt: string;
  mimeCategory: string;
  available: boolean;
  encryptionVersion?: 'e2ee-v1' | 'e2ee-v2' | 'e2ee-v3' | 'legacy';
  storageBackend?: string;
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
  inCloudCache?: boolean;
  cloudCacheProvider?: string | null;
  videoCacheProvider?: string | null;
  hasVideoCache?: boolean;
  driveFileId?: string | null;
  driveAccountId?: string | null;
  driveHeadId?: string | null;
  thumbInDrive?: boolean;
  thumbPackDriveId?: string | null;
  driveThumbAccountId?: string | null;
  thumbOffset?: number | null;
  thumbLength?: number | null;
  updatedAt?: string | null;
  // Photo gallery extensions
  mediaKind?: 'photo' | 'video' | 'document' | 'other';
  takenAt?: string;
  uploadedAt?: string;
  captureYear?: number;
  captureMonth?: string;
  captureDay?: string;
  isFavorite?: boolean;
  isArchived?: boolean;
  isDeleted?: boolean;
  isScreenshot?: boolean;
  width?: number;
  height?: number;
  durationMs?: number;
  cameraMake?: string;
  cameraModel?: string;
  gpsLat?: number;
  gpsLon?: number;
  locationLabel?: string;
  blurDataUrl?: string;
  aiTags?: string[];
}

export interface TimelineMonthBucket {
  year: number;
  month: string;
  count: number;
  photoCount: number;
  videoCount: number;
}

export interface AlbumCollection {
  id: string;
  title: string;
  encryptedTitle?: string | null;
  sortOrder: string;
  isExcludedFromMemories: boolean;
  mediaCount: number;
  coverItem: FileEntry | null;
  coverEntryId?: string | null;
  createdAt?: string;
  updatedAt?: string;
}

export interface SmartCollectionsSummary {
  allPhotos: number;
  favorites: number;
  recentlyAdded: number;
  videos: number;
  screenshots: number;
  documents: number;
  archived: number;
  trash: number;
}

export interface MemoryGroup {
  id: string;
  kind: 'on_this_day' | 'monthly' | 'travel';
  title: string;
  subtitle?: string;
  year?: number;
  yearsAgo?: number;
  month?: string;
  count?: number;
  totalCount?: number;
  photoCount?: number;
  videoCount?: number;
  isFavorite?: boolean;
  isHidden?: boolean;
  coverItem: FileEntry | null;
  items?: FileEntry[];
  sampleItems?: FileEntry[];
}

export interface MemoryPrefs {
  disabled: boolean;
  hiddenMemoryIds: string[];
  favoriteMemoryIds: string[];
  excludedDates: string[];
  excludedCollectionIds: string[];
}

export interface MemoriesResponse {
  disabled: boolean;
  monthDay: string;
  generatedAt?: string;
  onThisDay: MemoryGroup[];
  monthly: MemoryGroup[];
  recentHighlights: FileEntry[];
  trips?: DetectedTripDto[];
  prefs: MemoryPrefs;
}

export interface YearlyMonthSummary {
  month: string;
  monthIndex: number;
  photos: number;
  videos: number;
  total: number;
  sampleItems: FileEntry[];
}

export interface YearlyHighlightsResponse {
  year: number;
  title: string;
  availableYears: number[];
  isIncompleteYear: boolean;
  totalPhotos: number;
  totalVideos: number;
  totalItems: number;
  uniqueDays: number;
  mostActiveMonth: { month: string; photos: number; videos: number; total: number } | null;
  mostActiveDay: { date: string; count: number } | null;
  monthlyDistribution: YearlyMonthSummary[];
  favoriteItems: FileEntry[];
  highlightItems: FileEntry[];
  excludedPrivateCount: number;
  generatedAt: string;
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

export type IntelligencePriority = 'CRITICAL' | 'IMPORTANT' | 'INFORMATIONAL';

export type VisualCategory =
  | 'beaches'
  | 'mountains'
  | 'sunsets'
  | 'buildings'
  | 'nature'
  | 'food'
  | 'vehicles'
  | 'documents'
  | 'screenshots'
  | 'events';

export interface IntelligencePrefs {
  userId: string;
  enabled: boolean;
  dailyBriefingEnabled: boolean;
  briefingTime: string;
  timezone: string;
  quietHoursEnabled: boolean;
  quietStart: string;
  quietEnd: string;
  importantAlertsEnabled: boolean;
  storageWarnPct: number;
  storageCriticalPct: number;
  memoriesEnabled: boolean;
  tripsEnabled: boolean;
  locationGroupingEnabled: boolean;
  localVisualTaggingEnabled?: boolean;
  onDeviceNlpEnabled?: boolean;
  localOnlySearch?: boolean;
  searchHistoryEnabled?: boolean;
  personalizationEnabled: boolean;
  activityRetentionDays: number;
  updatedAt?: string;
}

export interface GuardianProviderStatus {
  provider: string;
  label: string;
  mode: string;
  configured: boolean;
  enabled: boolean;
  disconnected: boolean;
  needsReauth: boolean;
  usedBytes: number;
  budgetBytes: number;
  freeBytes?: number;
  utilizationPct: number;
  health: 'healthy' | 'warning' | 'critical' | 'reauth_required' | 'disconnected' | 'unconfigured';
  accountCount?: number;
  activeAccountCount?: number;
}

export interface GuardianRecommendation {
  id: string;
  severity: 'critical' | 'warning' | 'info';
  title: string;
  detail: string;
  actionRoute: string;
}

export interface GuardianResponse {
  checkedAt: string;
  overallHealth: 'healthy' | 'warning' | 'critical';
  thresholds: { warnPct: number; criticalPct: number };
  providers: GuardianProviderStatus[];
  queue: {
    pendingCount: number;
    retryableFailedCount: number;
    permanentFailedCount: number;
    stalledCount: number;
    videoFailures24h: number;
    onlineDeviceCount: number;
    totalDeviceCount: number;
    lastSuccessfulBackupAt: string | null;
  };
  recommendations: GuardianRecommendation[];
}

export interface ActivityEventDto {
  id: string;
  category: string;
  action: string;
  deviceId: string | null;
  provider: string | null;
  mediaKind: string | null;
  backupStatus: string | null;
  sizeBytes: number;
  itemCount: number;
  status: string;
  summary: Record<string, unknown>;
  occurredAt: string;
}

export interface IntelligenceNotificationDto {
  id: string;
  type: string;
  priority: IntelligencePriority;
  title: string;
  body: string;
  actionLabel: string;
  actionRoute: string;
  status: 'unread' | 'acknowledged' | 'dismissed' | 'snoozed';
  groupCount: number;
  createdAt: string;
  expiresAt?: string | null;
}

export interface DailyBriefingDto {
  id: string;
  dateKey: string;
  timezone: string;
  headline: string;
  bullets: string[];
  suggestion: { text: string; actionRoute: string };
  metrics: {
    photosAdded24h: number;
    videosAdded24h: number;
    backupsCompleted24h: number;
    pendingBackups: number;
    failedTransfers: number;
    overallHealth: string;
    onThisDayCount: number;
    pendingTripsCount: number;
  };
  generatedAt: string;
}

export interface DetectedTripDto {
  id: string;
  startDate: string;
  endDate: string;
  photoCount: number;
  videoCount: number;
  totalCount: number;
  entryIds: string[];
  encryptedTripMeta?: string | null;
  confidence: number;
  status: 'detected' | 'confirmed' | 'dismissed';
  coverEntryId?: string | null;
  coverDeviceId?: string | null;
  isUserEdited?: boolean;
  title?: string;
  destination?: string;
}

export interface LearnedPreferenceEntry {
  key: string;
  score: number;
  count: number;
  updatedAt?: string;
}

export interface PreferenceProfileDto {
  disabled: boolean;
  albums: LearnedPreferenceEntry[];
  memories: LearnedPreferenceEntry[];
  searchCategories: LearnedPreferenceEntry[];
  mediaKinds: LearnedPreferenceEntry[];
  notifications: LearnedPreferenceEntry[];
  explicitInterests: string[];
  updatedAt?: string | null;
}

export interface IntelligenceDashboardResponse {
  disabled?: boolean;
  briefing: DailyBriefingDto | null;
  notifications: IntelligenceNotificationDto[];
  unreadImportantCount: number;
  guardian: GuardianResponse | null;
  recentActivity: ActivityEventDto[];
  activitySummary: { total7d: number; byCategory: Record<string, number>; failedCount: number };
  recentMedia: FileEntry[];
  trips: DetectedTripDto[];
  onThisDayCount: number;
  memoriesDisabled?: boolean;
  prefs: IntelligencePrefs;
}
