import dotenv from 'dotenv';
import path from 'path';
import { fileURLToPath } from 'url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
dotenv.config({ path: path.resolve(__dirname, '../../.env') });

const maxRenderFileRelayBytesRaw = process.env.MAX_RENDER_FILE_RELAY_BYTES;
const maxRenderFileRelayBytes = Number(
  maxRenderFileRelayBytesRaw ||
    (process.env.NODE_ENV === 'production' ? 0 : 10 * 1024 * 1024)
);
if (!Number.isSafeInteger(maxRenderFileRelayBytes) || maxRenderFileRelayBytes < 0) {
  throw new Error('MAX_RENDER_FILE_RELAY_BYTES must be a non-negative integer');
}

export const config = {
  port: parseInt(process.env.PORT || '3000', 10),
  nodeEnv: process.env.NODE_ENV || 'development',
  isProd: process.env.NODE_ENV === 'production',
  mongodbUri: process.env.MONGODB_URI || '',
  mongodbDbName: process.env.MONGODB_DB_NAME || 'cloudora',
  useInMemoryDb: process.env.USE_INMEMORY_DB === 'true',
  sessionSecret:
    process.env.SESSION_SECRET ||
    (process.env.NODE_ENV === 'production'
      ? ''
      : 'dev-insecure-session-secret-change-in-production'),
  trustProxy: parseInt(process.env.TRUST_PROXY || '1', 10),
  corsOrigin: process.env.CORS_ORIGIN || 'http://localhost:5173',
  frontendOrigins: String(process.env.FRONTEND_ORIGINS || '')
    .split(',')
    .map((origin) => origin.trim())
    .filter(Boolean),
  maxRenderFileRelayBytes,
  heartbeatTimeoutMs: parseInt(process.env.HEARTBEAT_TIMEOUT_MS || '90000', 10),
  pairingCodeTtlMs: parseInt(process.env.PAIRING_CODE_TTL_MS || '600000', 10),
  b2: {
    endpoint: process.env.B2_ENDPOINT || '',
    region: process.env.B2_REGION || '',
    bucket: process.env.B2_BUCKET || '',
    keyId: process.env.B2_KEY_ID || '',
    applicationKey: process.env.B2_APPLICATION_KEY || '',
    // Hard 9.5 GiB cap by default to stay safely within Backblaze B2's 10 GB free tier
    maxQuotaBytes: parseInt(process.env.B2_MAX_QUOTA_BYTES || String(Math.floor(9.5 * 1024 * 1024 * 1024)), 10),
  },
  tigris: {
    endpoint: process.env.TIGRIS_ENDPOINT || 'https://fly.storage.tigris.dev',
    region: process.env.TIGRIS_REGION || 'auto',
    bucket: process.env.TIGRIS_BUCKET || '',
    accessKeyId: process.env.TIGRIS_ACCESS_KEY_ID || '',
    secretAccessKey: process.env.TIGRIS_SECRET_ACCESS_KEY || '',
    // Stay safely below Tigris's 5 GB published free Standard storage allowance
    freeStorageBudgetBytes: parseInt(
      process.env.TIGRIS_FREE_STORAGE_BUDGET_BYTES || String(Math.floor(4.5 * 1024 * 1024 * 1024)),
      10
    ),
    classAMonthlyLimit: parseInt(process.env.TIGRIS_CLASS_A_MONTHLY_LIMIT || '9000', 10),
    classBMonthlyLimit: parseInt(process.env.TIGRIS_CLASS_B_MONTHLY_LIMIT || '90000', 10),
  },
  dbbyte: {
    endpoint: process.env.DBBYTE_ENDPOINT || 'https://s3.dbbyte.com',
    region: process.env.DBBYTE_REGION || 'us-west-1',
    bucket: process.env.DBBYTE_BUCKET || '',
    accessKeyId: process.env.DBBYTE_ACCESS_KEY_ID || '',
    secretAccessKey: process.env.DBBYTE_SECRET_ACCESS_KEY || '',
    freeStorageBudgetBytes: parseInt(
      process.env.DBBYTE_FREE_STORAGE_BUDGET_BYTES || String(Math.floor(4.5 * 1024 * 1024 * 1024)),
      10
    ),
    classAMonthlyLimit: parseInt(process.env.DBBYTE_CLASS_A_MONTHLY_LIMIT || '9000', 10),
    classBMonthlyLimit: parseInt(process.env.DBBYTE_CLASS_B_MONTHLY_LIMIT || '90000', 10),
  },
  filebase: {
    endpoint: process.env.FILEBASE_ENDPOINT || 'https://s3.filebase.io',
    region: process.env.FILEBASE_REGION || 'us-east-1',
    bucket: process.env.FILEBASE_BUCKET || '',
    accessKeyId: process.env.FILEBASE_ACCESS_KEY_ID || '',
    secretAccessKey: process.env.FILEBASE_SECRET_ACCESS_KEY || '',
    maxQuotaBytes: parseInt(
      process.env.FILEBASE_MAX_QUOTA_BYTES || String(Math.floor(4.5 * 1024 * 1024 * 1024)),
      10
    ),
  },
  staging: {
    retentionDays: parseInt(process.env.STAGING_RETENTION_DAYS || '7', 10),
    maxConcurrentUploads: parseInt(process.env.STAGING_MAX_CONCURRENT_UPLOADS || '4', 10),
    maxConcurrentDownloads: parseInt(process.env.STAGING_MAX_CONCURRENT_DOWNLOADS || '4', 10),
    enableB2OfflineSharingFallback: process.env.ENABLE_B2_OFFLINE_SHARING_FALLBACK === 'true',
    b2EmergencyDailyEgressBudgetBytes: parseInt(
      process.env.B2_EMERGENCY_DAILY_EGRESS_BUDGET_BYTES || String(800 * 1024 * 1024),
      10
    ),
  },
  redis: {
    url: process.env.REDIS_URL || '',
  },
  cloudCredSecret: process.env.CLOUD_CREDENTIALS_SECRET || '',
  googleDrive: {
    clientId: process.env.GOOGLE_CLIENT_ID || '',
    clientSecret: process.env.GOOGLE_CLIENT_SECRET || '',
    redirectUri: process.env.GOOGLE_REDIRECT_URI || '',
    defaultLimitBytes: parseInt(
      process.env.GOOGLE_DRIVE_LIMIT_BYTES || String(15 * 1024 * 1024 * 1024),
      10
    ),
    defaultReservedScratchBytes: parseInt(
      process.env.GOOGLE_DRIVE_SCRATCH_BYTES || String(Math.floor(1.5 * 1024 * 1024 * 1024)),
      10
    ),
  },
};

if (config.isProd && !config.sessionSecret) {
  throw new Error('SESSION_SECRET environment variable is required in production');
}
if (config.isProd && !config.mongodbUri) {
  throw new Error('MONGODB_URI environment variable is required in production');
}
