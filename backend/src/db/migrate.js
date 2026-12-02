import { closeDb, initSchema } from './mongo.js';

async function run() {
  try {
    console.log('[Migrate] Initializing MongoDB indexes...');
    await initSchema();
    console.log('[Migrate] MongoDB indexes initialized successfully.');
  } finally {
    await closeDb();
  }
}

run().catch((err) => {
  console.error('[Migrate] Failed:', err);
  process.exit(1);
});
