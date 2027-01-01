import { MongoClient } from 'mongodb';
import { config } from '../config.js';

let clientInstance = null;
let dbInstance = null;

function createInMemoryDb() {
  const stores = new Map();
  const matchFilter = (doc, filter = {}) =>
    Object.entries(filter).every(([k, v]) => {
      if (v && typeof v === 'object' && !Array.isArray(v) && !(v instanceof Date)) {
        if ('$ne' in v) return doc[k] !== v.$ne;
        if ('$or' in v) return false;
      }
      return doc[k] === v;
    });

  const matchComplex = (doc, filter = {}) => {
    if (filter.$and) {
      if (!filter.$and.every((sub) => matchComplex(doc, sub))) return false;
    }
    if (filter.$or) {
      if (!filter.$or.some((sub) => matchComplex(doc, sub))) return false;
    }
    return Object.entries(filter).every(([k, v]) => {
      if (k === '$or' || k === '$and') return true;
      const val = doc[k];
      if (v && typeof v === 'object' && !Array.isArray(v) && !(v instanceof Date)) {
        if ('$regex' in v) {
          const flags = v.$options || '';
          return new RegExp(v.$regex, flags).test(String(val ?? ''));
        }
        if ('$ne' in v) {
          if (Array.isArray(val)) return !val.includes(v.$ne);
          return val !== v.$ne;
        }
        if ('$exists' in v) {
          return v.$exists ? val !== undefined : val === undefined;
        }
        if ('$in' in v) {
          if (!Array.isArray(v.$in)) return false;
          if (Array.isArray(val)) return val.some((item) => v.$in.includes(item));
          return v.$in.includes(val);
        }
        if ('$nin' in v) {
          if (!Array.isArray(v.$nin)) return true;
          if (Array.isArray(val)) return !val.some((item) => v.$nin.includes(item));
          return !v.$nin.includes(val);
        }
        if ('$lt' in v || '$lte' in v || '$gt' in v || '$gte' in v) {
          const dv = val instanceof Date ? val.getTime() : val;
          if (dv === undefined || dv === null) return false;
          if ('$lt' in v && !(dv < (v.$lt instanceof Date ? v.$lt.getTime() : v.$lt))) return false;
          if ('$lte' in v && !(dv <= (v.$lte instanceof Date ? v.$lte.getTime() : v.$lte))) return false;
          if ('$gt' in v && !(dv > (v.$gt instanceof Date ? v.$gt.getTime() : v.$gt))) return false;
          if ('$gte' in v && !(dv >= (v.$gte instanceof Date ? v.$gte.getTime() : v.$gte))) return false;
          return true;
        }
      }
      if (Array.isArray(val) && !Array.isArray(v)) {
        return val.includes(v);
      }
      return val === v;
    });
  };

  const getStore = (name) => {
    if (!stores.has(name)) stores.set(name, []);
    return stores.get(name);
  };

  return {
    command: async () => ({ ok: 1 }),
    collection(name) {
      const arr = getStore(name);
      return {
        createIndex: async () => name,
        countDocuments: async (filter = {}) => arr.filter((d) => matchComplex(d, filter)).length,
        findOne: async (filter = {}) => {
          const found = arr.find((d) => matchComplex(d, filter));
          return found ? structuredClone(found) : null;
        },
        find: (filter = {}) => {
          let rows = arr.filter((d) => matchComplex(d, filter)).map((d) => structuredClone(d));
          const cursor = {
            sort(spec = {}) {
              const entries = Object.entries(spec);
              rows.sort((a, b) => {
                for (const [k, dir] of entries) {
                  const av = a[k] ?? '';
                  const bv = b[k] ?? '';
                  if (av < bv) return -1 * dir;
                  if (av > bv) return 1 * dir;
                }
                return 0;
              });
              return cursor;
            },
            skip(n) {
              rows = rows.slice(Math.max(0, Number(n) || 0));
              return cursor;
            },
            limit(n) {
              rows = rows.slice(0, n);
              return cursor;
            },
            project(spec = {}) {
              const keys = Object.entries(spec);
              const includeMode = keys.some(([, v]) => v === 1);
              rows = rows.map((d) => {
                if (includeMode) {
                  const out = {};
                  for (const [k, v] of keys) if (v === 1 && k in d) out[k] = d[k];
                  return out;
                }
                const out = { ...d };
                for (const [k, v] of keys) if (v === 0) delete out[k];
                return out;
              });
              return cursor;
            },
            toArray: async () => rows,
          };
          return cursor;
        },
        insertOne: async (doc) => {
          arr.push(structuredClone(doc));
          return { acknowledged: true, insertedId: doc._id || doc.id };
        },
        updateOne: async (filter, update, opts = {}) => {
          const idx = arr.findIndex((d) => matchComplex(d, filter));
          if (idx === -1) {
            if (opts.upsert) {
              const created = { ...(update.$setOnInsert || {}), ...(update.$set || {}) };
              arr.push(structuredClone(created));
              return { matchedCount: 0, modifiedCount: 0, upsertedCount: 1 };
            }
            return { matchedCount: 0, modifiedCount: 0 };
          }
          if (update.$set) Object.assign(arr[idx], structuredClone(update.$set));
          if (update.$inc) {
            for (const [k, delta] of Object.entries(update.$inc)) {
              arr[idx][k] = Number(arr[idx][k] || 0) + Number(delta || 0);
            }
          }
          if (update.$unset) {
            for (const k of Object.keys(update.$unset)) delete arr[idx][k];
          }
          return { matchedCount: 1, modifiedCount: 1 };
        },
        updateMany: async (filter, update) => {
          let count = 0;
          for (const d of arr) {
            if (matchComplex(d, filter)) {
              if (update.$set) Object.assign(d, structuredClone(update.$set));
              if (update.$inc) {
                for (const [k, delta] of Object.entries(update.$inc)) {
                  d[k] = Number(d[k] || 0) + Number(delta || 0);
                }
              }
              if (update.$unset) {
                for (const k of Object.keys(update.$unset)) delete d[k];
              }
              count++;
            }
          }
          return { matchedCount: count, modifiedCount: count };
        },
        deleteOne: async (filter) => {
          const idx = arr.findIndex((d) => matchComplex(d, filter));
          if (idx === -1) return { deletedCount: 0 };
          arr.splice(idx, 1);
          return { deletedCount: 1 };
        },
        findOneAndDelete: async (filter) => {
          const idx = arr.findIndex((d) => matchComplex(d, filter));
          if (idx === -1) return null;
          return structuredClone(arr.splice(idx, 1)[0]);
        },
        deleteMany: async (filter) => {
          let deleted = 0;
          for (let i = arr.length - 1; i >= 0; i--) {
            if (matchComplex(arr[i], filter)) {
              arr.splice(i, 1);
              deleted++;
            }
          }
          return { deletedCount: deleted };
        },
        bulkWrite: async (ops = []) => {
          let upsertedCount = 0;
          let modifiedCount = 0;
          let insertedCount = 0;
          let deletedCount = 0;
          for (const op of ops) {
            if (op.updateOne) {
              const { filter, update, upsert } = op.updateOne;
              const idx = arr.findIndex((d) => matchComplex(d, filter));
              if (idx === -1) {
                if (upsert) {
                  const created = { ...(update.$setOnInsert || {}), ...(update.$set || {}) };
                  arr.push(structuredClone(created));
                  upsertedCount++;
                }
              } else {
                if (update.$set) Object.assign(arr[idx], structuredClone(update.$set));
                if (update.$inc) {
                  for (const [k, delta] of Object.entries(update.$inc)) {
                    arr[idx][k] = Number(arr[idx][k] || 0) + Number(delta || 0);
                  }
                }
                if (update.$unset) {
                  for (const k of Object.keys(update.$unset)) delete arr[idx][k];
                }
                modifiedCount++;
              }
            } else if (op.insertOne) {
              arr.push(structuredClone(op.insertOne.document));
              insertedCount++;
            } else if (op.deleteOne) {
              const idx = arr.findIndex((d) => matchComplex(d, op.deleteOne.filter));
              if (idx !== -1) {
                arr.splice(idx, 1);
                deletedCount++;
              }
            }
          }
          return { upsertedCount, modifiedCount, insertedCount, deletedCount };
        },
      };
    },
  };
}

export async function getDb() {
  if (dbInstance) return dbInstance;

  if (config.useInMemoryDb) {
    dbInstance = createInMemoryDb();
    return dbInstance;
  }

  if (!config.mongodbUri) {
    throw new Error('MONGODB_URI is not set. Configure MongoDB connection string.');
  }

  clientInstance = new MongoClient(config.mongodbUri, {
    maxPoolSize: 10,
    serverSelectionTimeoutMS: 10000,
  });
  await clientInstance.connect();
  dbInstance = clientInstance.db(config.mongodbDbName);
  return dbInstance;
}

export function getMongoClient() {
  return clientInstance;
}

export async function col(name) {
  const db = await getDb();
  return db.collection(name);
}

export async function pingDb() {
  const db = await getDb();
  await db.command({ ping: 1 });
}

export async function initSchema() {
  const db = await getDb();

  await db.collection('users').createIndex({ email: 1 }, { unique: true });
  await db.collection('users').createIndex({ id: 1 }, { unique: true });

  await db.collection('devices').createIndex({ id: 1 }, { unique: true });
  await db.collection('devices').createIndex({ user_id: 1 });

  await db.collection('storage_volumes').createIndex({ id: 1 }, { unique: true });
  await db.collection('storage_volumes').createIndex({ device_id: 1 });

  await db.collection('pairing_codes').createIndex({ code: 1 }, { unique: true });
  await db.collection('client_ws_tickets').createIndex({ expires_at: 1 }, { expireAfterSeconds: 0 });

  await db.collection('file_metadata_cache').createIndex({ id: 1 }, { unique: true });
  await db.collection('file_metadata_cache').createIndex({ device_id: 1, volume_key: 1, parent_path: 1 });
  await db.collection('file_metadata_cache').createIndex({ user_id: 1, drive_account_id: 1, drive_last_accessed_at: 1 });
  await db.collection('file_metadata_cache').createIndex({ user_id: 1, pinned_important: 1 });
  await db.collection('file_metadata_cache').createIndex({ user_id: 1, on_agent: 1 });
  await db.collection('file_metadata_cache').createIndex({ user_id: 1, is_deleted: 1, is_archived: 1, taken_at: -1 });
  await db.collection('file_metadata_cache').createIndex({ user_id: 1, media_kind: 1, is_deleted: 1, is_archived: 1, taken_at: -1 });
  await db.collection('file_metadata_cache').createIndex({ user_id: 1, is_deleted: 1, is_archived: 1, media_kind: 1, taken_at: -1, id: -1 });
  await db.collection('file_metadata_cache').createIndex({ user_id: 1, thumb_pack_drive_id: 1 });
  await db.collection('file_metadata_cache').createIndex({ user_id: 1, updated_at: 1, cached_at: 1 });
  await db.collection('file_metadata_cache').createIndex({ user_id: 1, capture_year: 1, capture_month: 1 });
  await db.collection('file_metadata_cache').createIndex({ user_id: 1, capture_day: 1 });
  await db.collection('file_metadata_cache').createIndex({ user_id: 1, is_favorite: 1, is_deleted: 1 });

  await db.collection('file_thumbnails').createIndex({ id: 1 }, { unique: true });
  await db.collection('pending_agent_deletes').createIndex({ id: 1 }, { unique: true });
  await db.collection('pending_agent_deletes').createIndex({ device_id: 1 });

  await db.collection('collections').createIndex({ id: 1 }, { unique: true });
  await db.collection('collections').createIndex({ user_id: 1, updated_at: -1 });
  await db.collection('collection_items').createIndex({ id: 1 }, { unique: true });
  await db.collection('collection_items').createIndex({ collection_id: 1, added_at: -1 });
  await db.collection('collection_items').createIndex({ user_id: 1, entry_id: 1 });

  await db.collection('memory_prefs').createIndex({ user_id: 1 }, { unique: true });
  await db.collection('memory_cache').createIndex({ id: 1 }, { unique: true });
  await db.collection('yearly_summaries').createIndex({ id: 1 }, { unique: true });
  await db.collection('yearly_summaries').createIndex({ user_id: 1, year: -1 });

  await db.collection('google_drive_accounts').createIndex({ id: 1 }, { unique: true });
  await db.collection('google_drive_accounts').createIndex({ user_id: 1 });
  await db.collection('cloud_provider_configs').createIndex({ id: 1 }, { unique: true });
  await db.collection('cloud_provider_configs').createIndex({ user_id: 1, provider: 1 }, { unique: true });

  await db.collection('transfers').createIndex({ id: 1 }, { unique: true });
  await db.collection('transfers').createIndex({ user_id: 1, created_at: -1 });

  await db.collection('shared_links').createIndex({ token: 1 }, { unique: true });
  await db.collection('shared_links').createIndex({ user_id: 1 });

  await db.collection('audit_logs').createIndex({ created_at: -1 });

  await db.collection('device_keys').createIndex({ device_id: 1 }, { unique: true });
  await db.collection('device_keys').createIndex({ user_id: 1 });

  await db.collection('vault_envelopes').createIndex({ target_device_id: 1, key_version: 1 }, { unique: true });
  await db.collection('vault_envelopes').createIndex({ user_id: 1 });

  await db.collection('recovery_envelopes').createIndex({ user_id: 1 }, { unique: true });

  await db.collection('delivery_jobs').createIndex({ id: 1 }, { unique: true });
  await db.collection('delivery_jobs').createIndex({ user_id: 1, idempotency_key: 1 }, { unique: true });
  await db.collection('delivery_jobs').createIndex({ dest_device_id: 1, status: 1, created_at: 1 });
  await db.collection('delivery_jobs').createIndex({ dest_device_id: 1, status: 1, updated_at: 1 });
  await db.collection('delivery_jobs').createIndex({ provider: 1, status: 1, expires_at: 1 });

  await db.collection('storage_provider_usage').createIndex({ id: 1 }, { unique: true });

  await db.collection('account_key_metadata').createIndex({ user_id: 1 }, { unique: true });
  await db.collection('vault_key_metadata').createIndex(
    { user_id: 1, vault_id: 1, key_version: 1 },
    { unique: true }
  );
  await db.collection('vault_key_metadata').createIndex({ user_id: 1, vault_type: 1, status: 1 });
  await db.collection('device_key_metadata').createIndex(
    { user_id: 1, device_id: 1 },
    { unique: true }
  );
  await db.collection('device_key_metadata').createIndex({ user_id: 1, enrollment_status: 1 });
  await db.collection('security_events').createIndex({ user_id: 1, created_at: -1 });
  await db.collection('flow_logs').createIndex({ id: 1 }, { unique: true });
  await db.collection('flow_logs').createIndex({ user_id: 1, created_at: -1 });

  // Personal Intelligence indexes
  await db.collection('file_metadata_cache').createIndex({ user_id: 1, is_deleted: 1, uploaded_at: -1 });
  await db.collection('file_metadata_cache').createIndex({ user_id: 1, is_deleted: 1, size: -1 });
  await db.collection('intelligence_prefs').createIndex({ user_id: 1 }, { unique: true });
  await db.collection('activity_events').createIndex({ id: 1 }, { unique: true });
  await db.collection('activity_events').createIndex({ user_id: 1, occurred_at: -1 });
  await db.collection('activity_events').createIndex({ user_id: 1, category: 1, occurred_at: -1 });
  await db.collection('detected_trips').createIndex({ id: 1 }, { unique: true });
  await db.collection('detected_trips').createIndex({ user_id: 1, start_date: -1 });
  await db.collection('intelligence_notifications').createIndex({ id: 1 }, { unique: true });
  await db.collection('intelligence_notifications').createIndex({ user_id: 1, created_at: -1 });
  await db.collection('intelligence_notifications').createIndex({ user_id: 1, dedup_key: 1, created_at: -1 });
  await db.collection('daily_briefings').createIndex({ id: 1 }, { unique: true });
  await db.collection('daily_briefings').createIndex({ user_id: 1, date_key: 1 }, { unique: true });
  await db.collection('preference_scores').createIndex({ user_id: 1 }, { unique: true });

  // Cloudora 3.0 — Time Capsule, Life Map, Personal Agent, Timeline & Automations
  await db.collection('capsules').createIndex({ id: 1 }, { unique: true });
  await db.collection('capsules').createIndex({ owner_user_id: 1, state: 1, updated_at: -1 });
  await db.collection('capsules').createIndex({ owner_user_id: 1, dedup_key: 1 }, { unique: true, sparse: true });
  await db.collection('capsules').createIndex({ owner_user_id: 1, capsule_type: 1, period_key: 1 });
  await db.collection('capsule_members').createIndex({ id: 1 }, { unique: true });
  await db.collection('capsule_members').createIndex({ capsule_id: 1, user_id: 1 }, { unique: true });
  await db.collection('capsule_members').createIndex({ user_id: 1, status: 1 });
  await db.collection('capsule_events').createIndex({ id: 1 }, { unique: true });
  await db.collection('capsule_events').createIndex({ capsule_id: 1, created_at: -1 });
  await db.collection('capsule_release_jobs').createIndex({ id: 1 }, { unique: true });
  await db.collection('capsule_release_jobs').createIndex({ capsule_id: 1 }, { unique: true });
  await db.collection('capsule_release_jobs').createIndex({ status: 1, unlock_at_ms: 1 });
  await db.collection('capsule_generation_jobs').createIndex({ id: 1 }, { unique: true });
  await db.collection('capsule_generation_jobs').createIndex({ user_id: 1, idempotency_key: 1 }, { unique: true });
  await db.collection('capsule_generation_jobs').createIndex({ user_id: 1, status: 1, updated_at: -1 });
  await db.collection('capsule_key_envelopes').createIndex({ id: 1 }, { unique: true });
  await db.collection('capsule_key_envelopes').createIndex({ capsule_id: 1, user_id: 1, device_id: 1 }, { unique: true });
  await db.collection('capsule_user_preferences').createIndex({ user_id: 1 }, { unique: true });

  await db.collection('life_places').createIndex({ id: 1 }, { unique: true });
  await db.collection('life_places').createIndex({ user_id: 1, updated_at: -1 });
  await db.collection('life_trips').createIndex({ id: 1 }, { unique: true });
  await db.collection('life_trips').createIndex({ user_id: 1, start_ms: -1 });
  await db.collection('life_media_locations').createIndex({ id: 1 }, { unique: true });
  await db.collection('life_media_locations').createIndex({ user_id: 1, media_id: 1 }, { unique: true });
  await db.collection('life_media_locations').createIndex({ user_id: 1, place_id: 1 });
  await db.collection('life_journals').createIndex({ id: 1 }, { unique: true });
  await db.collection('life_journals').createIndex({ user_id: 1, place_id: 1, updated_at: -1 });

  await db.collection('personal_timeline_events').createIndex({ id: 1 }, { unique: true });
  await db.collection('personal_timeline_events').createIndex({ user_id: 1, idempotency_key: 1 }, { unique: true });
  await db.collection('personal_timeline_events').createIndex({ user_id: 1, occurred_at_ms: -1 });

  await db.collection('agent_sessions').createIndex({ id: 1 }, { unique: true });
  await db.collection('agent_sessions').createIndex({ user_id: 1, updated_at: -1 });
  await db.collection('agent_messages').createIndex({ id: 1 }, { unique: true });
  await db.collection('agent_messages').createIndex({ session_id: 1, created_at: 1 });
  await db.collection('agent_actions').createIndex({ id: 1 }, { unique: true });
  await db.collection('agent_actions').createIndex({ user_id: 1, idempotency_key: 1 }, { unique: true });
  await db.collection('agent_actions').createIndex({ user_id: 1, status: 1, created_at: -1 });
  await db.collection('agent_memories').createIndex({ id: 1 }, { unique: true });
  await db.collection('agent_memories').createIndex({ user_id: 1, relation_key: 1 }, { unique: true });
  await db.collection('agent_memories').createIndex({ user_id: 1, entity_id: 1 });
  await db.collection('agent_tool_permissions').createIndex({ id: 1 }, { unique: true });
  await db.collection('agent_tool_permissions').createIndex({ user_id: 1, namespace: 1 }, { unique: true });
  await db.collection('agent_automations').createIndex({ id: 1 }, { unique: true });
  await db.collection('agent_automations').createIndex({ user_id: 1, status: 1, updated_at: -1 });
  await db.collection('agent_automation_runs').createIndex({ id: 1 }, { unique: true });
  await db.collection('agent_automation_runs').createIndex({ automation_id: 1, started_at: -1 });
  await db.collection('agent_knowledge_index').createIndex({ id: 1 }, { unique: true });
  await db.collection('agent_knowledge_index').createIndex({ user_id: 1, entity_id: 1 }, { unique: true });
  await db.collection('agent_audit_logs').createIndex({ id: 1 }, { unique: true });
  await db.collection('agent_audit_logs').createIndex({ user_id: 1, created_at: -1 });

  // Reset any stale online devices to offline on server boot
  await db.collection('devices').updateMany({ status: 'online' }, { $set: { status: 'offline' } });
}

export async function closeDb() {
  if (clientInstance) {
    await clientInstance.close();
    clientInstance = null;
  }
  dbInstance = null;
}
