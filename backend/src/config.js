import dotenv from 'dotenv';
import path from 'path';
import { fileURLToPath } from 'url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
dotenv.config({ path: path.resolve(__dirname, '../../.env') });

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
};

if (config.isProd && !config.sessionSecret) {
  throw new Error('SESSION_SECRET environment variable is required in production');
}
if (config.isProd && !config.mongodbUri) {
  throw new Error('MONGODB_URI environment variable is required in production');
}
