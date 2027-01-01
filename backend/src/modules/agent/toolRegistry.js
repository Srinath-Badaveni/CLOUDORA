import crypto from 'node:crypto';
import { col } from '../../db/mongo.js';
import { authorizeToolExecution } from '../permissions/permissionService.js';
import { indexKnowledgeEntity, searchPersonalKnowledge } from './knowledgeEngine.js';
import { recordStructuredMemory, searchMemories } from './memoryManager.js';
import { listCapsulesForUser, createOrUpdateCapsule } from '../capsule/capsuleService.js';
import { listTimelineEvents } from '../timeline/timelineService.js';

const TOOL_TIMEOUT_MS = 10000;

function withTimeout(promise, ms = TOOL_TIMEOUT_MS) {
  return Promise.race([
    promise,
    new Promise((_, reject) => setTimeout(() => reject(Object.assign(new Error('Tool execution timed out'), { status: 504 })), ms)),
  ]);
}

/**
 * Typed, permission-checked internal Tool Registry.
 * Model output can NEVER execute arbitrary shell/DB queries or bypass authorization.
 */
export const REGISTERED_TOOLS = {
  'media.search': {
    namespace: 'media',
    level: 'READ',
    isDestructive: false,
    description: 'Search authorized photos, videos, and files',
    execute: async (userId, args = {}) =>
      searchPersonalKnowledge(userId, { query: args.query || '', entities: args.entities || {}, limit: 25 }),
  },
  'media.find_duplicates': {
    namespace: 'media',
    level: 'READ',
    isDestructive: false,
    description: 'Find duplicate photos or videos by content hash or filename/size',
    execute: async (userId, args = {}) => {
      const cacheCol = await col('file_metadata_cache');
      const mediaKind = args.entities?.mediaKind;
      const filter = {
        user_id: userId,
        is_dir: false,
        is_deleted: { $ne: true },
        is_thumb_pack: { $ne: true },
        ...(mediaKind === 'photo' || mediaKind === 'video' ? { media_kind: mediaKind } : {}),
      };
      const items = await cacheCol.find(filter).limit(500).toArray();
      const groups = new Map();
      for (const item of items) {
        const key = item.sha256 || `${item.file_name || ''}:${item.size_bytes || 0}`;
        if (!key || key === ':0') continue;
        if (!groups.has(key)) groups.set(key, []);
        groups.get(key).push(item);
      }
      const duplicates = [];
      for (const [key, list] of groups.entries()) {
        if (list.length > 1) {
          duplicates.push({
            id: `dup_${key.slice(0, 16)}`,
            sourceType: 'duplicate_group',
            title: `${list[0].file_name || 'Media'} (${list.length} copies)`,
            subtitle: `Size: ${list[0].size_bytes || 0} bytes`,
            ref: { entryIds: list.map((x) => x.entry_id || x.id) },
          });
        }
      }
      return duplicates.slice(0, 25);
    },
  },
  'media.create_collection': {
    namespace: 'media',
    level: 'WRITE',
    isDestructive: false,
    description: 'Create a media collection from verified item IDs',
    execute: async (userId, args = {}) => {
      const name = String(args.name || 'Agent Collection').trim().slice(0, 100);
      const colls = await col('collections');
      const id = `coll_${crypto.randomUUID()}`;
      const now = new Date();
      const doc = {
        id,
        user_id: userId,
        name,
        item_ids: Array.isArray(args.itemIds) ? args.itemIds.slice(0, 200) : [],
        created_at: now,
        updated_at: now,
      };
      await colls.insertOne(doc);
      return doc;
    },
  },
  'documents.search': {
    namespace: 'documents',
    level: 'READ',
    isDestructive: false,
    description: 'Search authorized PDFs and documents',
    execute: async (userId, args = {}) =>
      searchPersonalKnowledge(userId, {
        query: args.query || '',
        entities: { ...(args.entities || {}), mediaKind: 'document' },
        limit: 25,
      }),
  },
  'documents.index': {
    namespace: 'documents',
    level: 'WRITE',
    isDestructive: false,
    description: 'Index a document or note into Personal Knowledge',
    execute: async (userId, args = {}) =>
      indexKnowledgeEntity(userId, {
        entityId: args.entityId,
        sourceType: args.sourceType || 'document',
        title: args.title || 'Indexed Document',
        summary: args.summary || '',
        keywords: args.keywords || [],
      }),
  },
  'capsule.list': {
    namespace: 'capsule',
    level: 'READ',
    isDestructive: false,
    description: 'List user Time Capsules and upcoming unlocks',
    execute: async (userId) => listCapsulesForUser(userId),
  },
  'capsule.create_draft': {
    namespace: 'capsule',
    level: 'WRITE',
    isDestructive: false,
    description: 'Create a private Time Capsule draft',
    execute: async (userId, args = {}) => createOrUpdateCapsule(userId, args),
  },
  'devices.status': {
    namespace: 'devices',
    level: 'READ',
    isDestructive: false,
    description: 'Check connected Agent devices, online status, and battery',
    execute: async (userId) => {
      const devCol = await col('devices');
      return devCol
        .find({ user_id: userId, status: { $ne: 'revoked' } })
        .project({ id: 1, name: 1, status: 1, last_seen_at: 1, battery_pct: 1 })
        .toArray();
    },
  },
  'storage.summary': {
    namespace: 'storage',
    level: 'READ',
    isDestructive: false,
    description: 'Summarize storage usage, provider health, and failed delivery jobs',
    execute: async (userId) => {
      const jobsCol = await col('delivery_jobs');
      const volsCol = await col('storage_volumes');
      const [failedJobs, volumes] = await Promise.all([
        jobsCol
          .find({ user_id: userId, status: { $in: ['FAILED_RETRYABLE', 'FAILED_PERMANENT'] } })
          .sort({ updated_at: -1 })
          .limit(20)
          .toArray(),
        volsCol.find({ user_id: userId }).toArray(),
      ]);
      return { failedJobsCount: failedJobs.length, failedJobs, volumes };
    },
  },
  'storage.delete_items': {
    namespace: 'storage',
    level: 'EXECUTE',
    isDestructive: true,
    description: 'Permanently delete files (requires explicit user approval)',
    execute: async (_userId, args = {}) => ({
      approvedExecution: true,
      note: `Validated deletion request for ${(args.entryIds || []).length} item(s).`,
    }),
  },
  'timeline.summary': {
    namespace: 'timeline',
    level: 'READ',
    isDestructive: false,
    description: 'Summarize recent personal timeline events',
    execute: async (userId, args = {}) =>
      listTimelineEvents(userId, { limit: Number(args.limit || 30) }),
  },
  'productivity.create_task': {
    namespace: 'productivity',
    level: 'WRITE',
    isDestructive: false,
    description: 'Create a personal task or weekly plan item',
    execute: async (userId, args = {}) =>
      recordStructuredMemory({
        userId,
        category: 'WORKFLOW',
        entityId: `task_${crypto.randomUUID().slice(0, 8)}`,
        summary: String(args.title || args.query || 'Planned task').slice(0, 240),
        importance: 0.8,
        tags: ['task', 'productivity'],
      }),
  },
  'productivity.list_tasks': {
    namespace: 'productivity',
    level: 'READ',
    isDestructive: false,
    description: 'List personal tasks and workflow memories',
    execute: async (userId) => searchMemories(userId, { category: 'WORKFLOW', limit: 20 }),
  },
  'dev.project_context': {
    namespace: 'developer',
    level: 'READ',
    isDestructive: false,
    description: 'Retrieve project memories, technical decisions, and indexed docs',
    execute: async (userId, args = {}) => {
      const [mems, docs] = await Promise.all([
        searchMemories(userId, { query: args.query || '', category: 'PROJECT', limit: 15 }),
        searchPersonalKnowledge(userId, { query: args.query || 'project', limit: 15 }),
      ]);
      return [
        ...mems.map((m) => ({ id: m.id, sourceType: 'project_memory', title: m.encrypted_summary })),
        ...docs,
      ];
    },
  },
};

export async function validateAndRunTool(userId, toolName, args = {}, { approvedByUser = false } = {}) {
  const tool = REGISTERED_TOOLS[toolName];
  if (!tool) {
    throw Object.assign(new Error(`Unregistered tool: ${toolName}`), { status: 400 });
  }
  if (args && typeof args !== 'object') {
    throw Object.assign(new Error('Tool arguments must be an object'), { status: 400 });
  }
  const auth = await authorizeToolExecution(userId, tool.namespace, {
    isDestructive: tool.isDestructive,
  });
  if (!auth.allowed) {
    throw Object.assign(new Error(auth.reason || 'Tool execution denied'), { status: 403 });
  }
  if (auth.requiresApproval && !approvedByUser) {
    return { status: 'WAITING_FOR_APPROVAL', requiresApproval: true, toolName, namespace: tool.namespace };
  }
  const result = await withTimeout(tool.execute(userId, args));
  return { status: 'COMPLETED', requiresApproval: false, toolName, namespace: tool.namespace, result };
}
