import pg from 'pg';
import { config } from '../config.js';

const { Pool } = pg;

let poolInstance = null;

export async function getPool() {
  if (poolInstance) return poolInstance;

  if (config.useInMemoryDb) {
    const { newDb } = await import('pg-mem');
    const mem = newDb();
    const { Pool: MemPool } = mem.adapters.createPg();
    poolInstance = new MemPool();
    return poolInstance;
  }

  if (!config.databaseUrl) {
    throw new Error(
      'DATABASE_URL is not set. Configure PostgreSQL DATABASE_URL (or USE_INMEMORY_DB=true for local tests).'
    );
  }

  poolInstance = new Pool({
    connectionString: config.databaseUrl,
    ssl: config.isProd ? { rejectUnauthorized: false } : false,
    max: 10,
    idleTimeoutMillis: 30000,
    connectionTimeoutMillis: 10000,
  });

  poolInstance.on('error', (err) => {
    console.error('[DB] Unexpected PostgreSQL pool error:', err.message);
  });

  return poolInstance;
}

export async function query(text, params = []) {
  const pool = await getPool();
  return pool.query(text, params);
}

export async function initSchema() {
  const pool = await getPool();

  await pool.query(`
    CREATE TABLE IF NOT EXISTS users (
      id TEXT PRIMARY KEY,
      email TEXT UNIQUE NOT NULL,
      display_name TEXT NOT NULL,
      password_hash TEXT NOT NULL,
      role TEXT NOT NULL DEFAULT 'owner',
      created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
    );
  `);

  await pool.query(`
    CREATE TABLE IF NOT EXISTS devices (
      id TEXT PRIMARY KEY,
      user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
      device_name TEXT NOT NULL,
      token_hash TEXT NOT NULL,
      status TEXT NOT NULL DEFAULT 'offline',
      agent_version TEXT,
      last_seen_at TIMESTAMPTZ,
      last_sync_at TIMESTAMPTZ,
      created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
      revoked_at TIMESTAMPTZ
    );
  `);

  await pool.query(`
    CREATE TABLE IF NOT EXISTS storage_volumes (
      id TEXT PRIMARY KEY,
      device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
      volume_key TEXT NOT NULL,
      label TEXT NOT NULL,
      mount_path TEXT,
      status TEXT NOT NULL,
      writable BOOLEAN NOT NULL DEFAULT FALSE,
      readable BOOLEAN NOT NULL DEFAULT FALSE,
      total_bytes BIGINT NOT NULL DEFAULT 0,
      used_bytes BIGINT NOT NULL DEFAULT 0,
      available_bytes BIGINT NOT NULL DEFAULT 0,
      adapter_type TEXT NOT NULL,
      details_json TEXT,
      updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
    );
  `);

  await pool.query(`
    CREATE TABLE IF NOT EXISTS pairing_codes (
      code TEXT PRIMARY KEY,
      user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
      device_name TEXT NOT NULL,
      expires_at TIMESTAMPTZ NOT NULL,
      used_at TIMESTAMPTZ,
      created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
    );
  `);

  await pool.query(`
    CREATE TABLE IF NOT EXISTS audit_logs (
      id TEXT PRIMARY KEY,
      user_id TEXT,
      device_id TEXT,
      event_type TEXT NOT NULL,
      ip_address TEXT,
      details_json TEXT,
      created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
    );
  `);

  await pool.query(`
    CREATE TABLE IF NOT EXISTS file_metadata_cache (
      id TEXT PRIMARY KEY,
      device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
      volume_key TEXT NOT NULL,
      relative_path TEXT NOT NULL,
      parent_path TEXT NOT NULL,
      name TEXT NOT NULL,
      is_dir BOOLEAN NOT NULL DEFAULT FALSE,
      size BIGINT NOT NULL DEFAULT 0,
      modified_at TIMESTAMPTZ,
      mime_category TEXT NOT NULL DEFAULT 'file',
      cached_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
    );
  `);

  await pool.query(`
    CREATE INDEX IF NOT EXISTS "IDX_file_cache_parent"
    ON file_metadata_cache (device_id, volume_key, parent_path);
  `);

  await pool.query(`
    CREATE TABLE IF NOT EXISTS transfers (
      id TEXT PRIMARY KEY,
      user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
      device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
      volume_key TEXT NOT NULL,
      direction TEXT NOT NULL,
      file_name TEXT NOT NULL,
      relative_path TEXT NOT NULL,
      total_size BIGINT NOT NULL DEFAULT 0,
      bytes_transferred BIGINT NOT NULL DEFAULT 0,
      sha256 TEXT,
      status TEXT NOT NULL,
      error_message TEXT,
      created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
      updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
    );
  `);

  await pool.query(`
    CREATE TABLE IF NOT EXISTS shared_links (
      token TEXT PRIMARY KEY,
      user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
      device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
      volume_key TEXT NOT NULL,
      relative_path TEXT NOT NULL,
      file_name TEXT NOT NULL,
      expires_at TIMESTAMPTZ,
      revoked_at TIMESTAMPTZ,
      created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
    );
  `);

  await pool.query(`
    CREATE TABLE IF NOT EXISTS "session" (
      "sid" VARCHAR NOT NULL PRIMARY KEY,
      "sess" JSON NOT NULL,
      "expire" TIMESTAMP(6) NOT NULL
    );
  `);

  await pool.query(`
    CREATE INDEX IF NOT EXISTS "IDX_session_expire" ON "session" ("expire");
  `);

  // Mark any previously 'online' devices as 'offline' on server boot until they reconnect
  await pool.query(`
    UPDATE devices SET status = 'offline' WHERE status = 'online';
  `);
}

export async function closePool() {
  if (poolInstance) {
    await poolInstance.end();
    poolInstance = null;
  }
}
