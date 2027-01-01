import crypto from 'node:crypto';
import { col } from '../../db/mongo.js';
import { appendTimelineEvent } from '../timeline/timelineService.js';

export const CAPSULE_TYPES = new Set([
  'DAILY',
  'MONTHLY',
  'YEARLY',
  'EVENT',
  'TRAVEL',
  'PEOPLE',
  'FUTURE',
  'LIFE_ARCHIVE',
  'PERSONAL',
  'FUTURE_SELF',
  'FAMILY',
  'FRIENDS',
  'COLLABORATIVE',
]);
export const CAPSULE_STATES = new Set([
  'DISCOVERED',
  'GROUPED',
  'GENERATED',
  'DRAFT',
  'SEALED',
  'ELIGIBLE',
  'OPENED',
  'PROCESSING',
  'SYNC_PENDING',
  'SYNCED',
  'FAILED',
  'REVOKED',
  'EXPIRED',
]);

function haversineMeters(lat1, lon1, lat2, lon2) {
  const R = 6371000;
  const toRad = (d) => (d * Math.PI) / 180;
  const dLat = toRad(lat2 - lat1);
  const dLon = toRad(lon2 - lon1);
  const a =
    Math.sin(dLat / 2) ** 2 +
    Math.cos(toRad(lat1)) * Math.cos(toRad(lat2)) * Math.sin(dLon / 2) ** 2;
  return 2 * R * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
}

export function evaluateUnlockConditions(conditions = [], proof = {}) {
  if (!Array.isArray(conditions) || conditions.length === 0) return true;
  const now = Date.now();
  return conditions.every((c) => {
    const t = String(c.conditionType || '').toUpperCase();
    if (t === 'DATE') {
      return Number(c.unlockAtMs || 0) > 0 && now >= Number(c.unlockAtMs);
    }
    if (t === 'LOCATION') {
      if (proof?.latitude == null || proof?.longitude == null || c.latitude == null || c.longitude == null) {
        return false;
      }
      const dist = haversineMeters(
        Number(proof.latitude),
        Number(proof.longitude),
        Number(c.latitude),
        Number(c.longitude)
      );
      return dist <= Number(c.radiusMeters || 150);
    }
    if (t === 'MILESTONE') {
      return Boolean(c.satisfied) || (proof?.milestoneKey && proof.milestoneKey === c.milestoneKey);
    }
    return false;
  });
}

async function recordCapsuleEvent(capsuleId, userId, eventType, details = {}) {
  const eventsCol = await col('capsule_events');
  await eventsCol.insertOne({
    id: `cev_${crypto.randomUUID()}`,
    capsule_id: capsuleId,
    user_id: userId,
    event_type: eventType,
    details,
    created_at: new Date(),
  });
}

export async function createOrUpdateCapsule(userId, body = {}) {
  const capsulesCol = await col('capsules');
  const membersCol = await col('capsule_members');
  const capsuleId = String(body.id || `cap_${crypto.randomUUID()}`);
  const capsuleType = CAPSULE_TYPES.has(String(body.capsuleType || '').toUpperCase())
    ? String(body.capsuleType).toUpperCase()
    : 'PERSONAL';
  const now = new Date();

  const existing = await capsulesCol.findOne({ id: capsuleId });
  if (existing && existing.owner_user_id !== userId) {
    throw Object.assign(new Error('Only capsule owner can modify draft'), { status: 403 });
  }
  if (existing && existing.state !== 'DRAFT') {
    throw Object.assign(new Error(`Cannot edit capsule in state ${existing.state}`), { status: 409 });
  }

  const doc = {
    id: capsuleId,
    owner_user_id: userId,
    title: String(body.title || 'Untitled Time Capsule').slice(0, 120),
    capsule_type: capsuleType,
    state: 'DRAFT',
    encrypted_payload: String(body.encryptedPayload || ''),
    attachments: Array.isArray(body.attachments) ? body.attachments.slice(0, 100) : [],
    unlock_conditions: Array.isArray(body.unlockConditions) ? body.unlockConditions.slice(0, 10) : [],
    version: existing ? Number(existing.version || 1) + 1 : 1,
    is_deleted: false,
    created_at: existing?.created_at || now,
    updated_at: now,
  };
  await capsulesCol.updateOne({ id: capsuleId }, { $set: doc }, { upsert: true });

  // Ensure owner membership envelope exists
  const ownerEnvelope = String(body.ownerWrappedKey || body.wrappedCapsuleKey || '');
  await membersCol.updateOne(
    { capsule_id: capsuleId, user_id: userId },
    {
      $set: {
        role: 'owner',
        status: 'active',
        wrapped_capsule_key: ownerEnvelope,
        updated_at: now,
      },
      $setOnInsert: {
        id: `cmem_${crypto.randomUUID()}`,
        capsule_id: capsuleId,
        user_id: userId,
        created_at: now,
      },
    },
    { upsert: true }
  );

  await recordCapsuleEvent(capsuleId, userId, 'CAPSULE_CREATED', { capsuleType });
  await appendTimelineEvent({
    userId,
    entityId: capsuleId,
    entityType: 'capsule',
    moduleName: 'capsule',
    eventType: 'CAPSULE_CREATED',
    version: doc.version,
    publicSummary: `Created ${capsuleType.toLowerCase()} capsule: ${doc.title}`,
  });
  return doc;
}

export async function sealCapsule(userId, capsuleId, { unlockConditions, keyEnvelopes = [] } = {}) {
  const capsulesCol = await col('capsules');
  const membersCol = await col('capsule_members');
  const jobsCol = await col('capsule_release_jobs');
  const cap = await capsulesCol.findOne({ id: capsuleId });
  if (!cap) throw Object.assign(new Error('Capsule not found'), { status: 404 });
  if (cap.owner_user_id !== userId) throw Object.assign(new Error('Forbidden'), { status: 403 });
  if (cap.state !== 'DRAFT' && cap.state !== 'GENERATED' && cap.state !== 'GROUPED') {
    throw Object.assign(new Error(`Capsule is already ${cap.state}`), { status: 409 });
  }

  const conditions = Array.isArray(unlockConditions) && unlockConditions.length > 0
    ? unlockConditions
    : cap.unlock_conditions || [];
  const nextState = evaluateUnlockConditions(conditions, {}) ? 'ELIGIBLE' : 'SEALED';
  const now = new Date();
  const nextVer = Number(cap.version || 1) + 1;

  await capsulesCol.updateOne(
    { id: capsuleId },
    {
      $set: {
        state: nextState,
        unlock_conditions: conditions,
        sealed_at: now,
        version: nextVer,
        updated_at: now,
      },
    }
  );

  for (const env of Array.isArray(keyEnvelopes) ? keyEnvelopes : []) {
    if (!env?.userId || !env?.wrappedCapsuleKey) continue;
    await membersCol.updateOne(
      { capsule_id: capsuleId, user_id: String(env.userId) },
      {
        $set: {
          wrapped_capsule_key: String(env.wrappedCapsuleKey),
          device_id: String(env.deviceId || ''),
          status: 'active',
          updated_at: now,
        },
        $setOnInsert: {
          id: `cmem_${crypto.randomUUID()}`,
          capsule_id: capsuleId,
          user_id: String(env.userId),
          role: String(env.userId) === userId ? 'owner' : 'recipient',
          created_at: now,
        },
      },
      { upsert: true }
    );
  }

  const dateCond = conditions.find((c) => String(c.conditionType || '').toUpperCase() === 'DATE');
  if (dateCond?.unlockAtMs) {
    await jobsCol.updateOne(
      { capsule_id: capsuleId },
      {
        $set: {
          unlock_at_ms: Number(dateCond.unlockAtMs),
          status: nextState === 'ELIGIBLE' ? 'eligible' : 'scheduled',
          updated_at: now,
        },
        $setOnInsert: {
          id: `crel_${crypto.randomUUID()}`,
          capsule_id: capsuleId,
          created_at: now,
        },
      },
      { upsert: true }
    );
  }

  await recordCapsuleEvent(capsuleId, userId, 'CAPSULE_SEALED', { nextState });
  await appendTimelineEvent({
    userId,
    entityId: capsuleId,
    entityType: 'capsule',
    moduleName: 'capsule',
    eventType: 'CAPSULE_SEALED',
    version: nextVer,
    publicSummary: `Sealed capsule: ${cap.title}`,
  });
  return capsulesCol.findOne({ id: capsuleId });
}

export async function inviteCapsuleMember(userId, capsuleId, { recipientUserId, recipientEmail, recipientDeviceId, wrappedCapsuleKey }) {
  const capsulesCol = await col('capsules');
  const membersCol = await col('capsule_members');
  const usersCol = await col('users');
  const cap = await capsulesCol.findOne({ id: capsuleId });
  if (!cap) throw Object.assign(new Error('Capsule not found'), { status: 404 });
  if (cap.owner_user_id !== userId) throw Object.assign(new Error('Only owner can invite members'), { status: 403 });

  let targetUserId = String(recipientUserId || '').trim();
  if (!targetUserId && recipientEmail) {
    const u = await usersCol.findOne({ email: String(recipientEmail).trim().toLowerCase() });
    if (!u) throw Object.assign(new Error('Recipient user not found'), { status: 404 });
    targetUserId = u.id;
  }
  if (!targetUserId || !wrappedCapsuleKey) {
    throw Object.assign(new Error('recipientUserId/recipientEmail and wrappedCapsuleKey are required'), { status: 400 });
  }

  const now = new Date();
  await membersCol.updateOne(
    { capsule_id: capsuleId, user_id: targetUserId },
    {
      $set: {
        role: 'recipient',
        status: 'active',
        device_id: String(recipientDeviceId || ''),
        wrapped_capsule_key: String(wrappedCapsuleKey),
        updated_at: now,
      },
      $setOnInsert: {
        id: `cmem_${crypto.randomUUID()}`,
        capsule_id: capsuleId,
        user_id: targetUserId,
        created_at: now,
      },
    },
    { upsert: true }
  );
  await recordCapsuleEvent(capsuleId, userId, 'CAPSULE_MEMBER_INVITED', { targetUserId });
  return membersCol.findOne({ capsule_id: capsuleId, user_id: targetUserId });
}

export async function revokeCapsuleMember(userId, capsuleId, targetUserId, reason = '') {
  const capsulesCol = await col('capsules');
  const membersCol = await col('capsule_members');
  const cap = await capsulesCol.findOne({ id: capsuleId });
  if (!cap) throw Object.assign(new Error('Capsule not found'), { status: 404 });
  if (cap.owner_user_id !== userId) throw Object.assign(new Error('Only owner can revoke members'), { status: 403 });
  if (String(targetUserId) === userId) throw Object.assign(new Error('Owner cannot revoke self'), { status: 400 });

  await membersCol.updateOne(
    { capsule_id: capsuleId, user_id: String(targetUserId) },
    {
      $set: { status: 'revoked', revoked_at: new Date(), revoke_reason: String(reason || '').slice(0, 120) },
      $unset: { wrapped_capsule_key: '' },
    }
  );
  await recordCapsuleEvent(capsuleId, userId, 'CAPSULE_MEMBER_REVOKED', { targetUserId, reason });
}

export async function listCapsulesForUser(userId) {
  const membersCol = await col('capsule_members');
  const capsulesCol = await col('capsules');
  const memberships = await membersCol.find({ user_id: userId, status: 'active' }).toArray();
  if (memberships.length === 0) return [];
  const capIds = memberships.map((m) => m.capsule_id);
  const envByCap = new Map(memberships.map((m) => [m.capsule_id, m.wrapped_capsule_key || '']));
  const rows = await capsulesCol.find({ id: { $in: capIds }, is_deleted: { $ne: true } }).sort({ updated_at: -1 }).toArray();

  const out = [];
  for (const cap of rows) {
    let state = cap.state;
    if (state === 'SEALED' && evaluateUnlockConditions(cap.unlock_conditions || [], {})) {
      state = 'ELIGIBLE';
      await capsulesCol.updateOne({ id: cap.id }, { $set: { state: 'ELIGIBLE', updated_at: new Date() } });
    }
    out.push({
      ...cap,
      state,
      myWrappedKey: state === 'ELIGIBLE' || state === 'OPENED' || cap.owner_user_id === userId ? envByCap.get(cap.id) || '' : '',
    });
  }
  return out;
}

export async function openCapsule(userId, capsuleId, unlockProof = {}) {
  const membersCol = await col('capsule_members');
  const capsulesCol = await col('capsules');
  const member = await membersCol.findOne({ capsule_id: capsuleId, user_id: userId, status: 'active' });
  if (!member) throw Object.assign(new Error('Unauthorized capsule access'), { status: 403 });

  const cap = await capsulesCol.findOne({ id: capsuleId, is_deleted: { $ne: true } });
  if (!cap) throw Object.assign(new Error('Capsule not found'), { status: 404 });

  if (cap.state === 'DRAFT') {
    throw Object.assign(new Error('Capsule is still a draft and not sealed'), { status: 409 });
  }
  if (cap.state === 'SEALED') {
    const eligible = evaluateUnlockConditions(cap.unlock_conditions || [], unlockProof);
    if (!eligible) {
      throw Object.assign(new Error('Unlock conditions have not been met yet'), { status: 403 });
    }
  }

  const now = new Date();
  if (cap.state !== 'OPENED') {
    await capsulesCol.updateOne(
      { id: capsuleId },
      { $set: { state: 'OPENED', opened_at: now, version: Number(cap.version || 1) + 1, updated_at: now } }
    );
    await recordCapsuleEvent(capsuleId, userId, 'CAPSULE_OPENED', {});
    await appendTimelineEvent({
      userId,
      entityId: capsuleId,
      entityType: 'capsule',
      moduleName: 'capsule',
      eventType: 'CAPSULE_OPENED',
      version: Number(cap.version || 1) + 1,
      publicSummary: `Opened capsule: ${cap.title}`,
    });
  }

  const updated = await capsulesCol.findOne({ id: capsuleId });
  return { capsule: updated, keyEnvelope: member.wrapped_capsule_key || '' };
}
