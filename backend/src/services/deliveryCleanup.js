import { col } from '../db/mongo.js';
import { BackblazeB2EmergencyProvider } from './storage/BackblazeB2EmergencyProvider.js';
import { DbbyteStorageProvider } from './storage/DbbyteStorageProvider.js';
import { FilebaseStorageProvider } from './storage/FilebaseStorageProvider.js';
import { TigrisStorageProvider } from './storage/TigrisStorageProvider.js';

const SAFETY_AFTER_ACK_MS = 60 * 1000; // 1 minute safety window after verified ACK before deleting staging object
const INCOMPLETE_UPLOAD_TTL_MS = 24 * 60 * 60 * 1000; // 24h recovery window for abandoned multipart uploads

function getProviderInstance(providerName) {
  if (providerName === 'tigris') return new TigrisStorageProvider();
  if (providerName === 'dbbyte') return new DbbyteStorageProvider();
  if (providerName === 'filebase') return new FilebaseStorageProvider();
  if (providerName === 'b2_emergency') return new BackblazeB2EmergencyProvider();
  return null;
}

/**
 * Idempotent staging cleanup & recovery:
 * - Deletes staging objects ONLY when status === 'DELIVERED' (past safety window) or expired (`expires_at < now`).
 * - Aborts abandoned multipart uploads older than 24h.
 * - NEVER deletes active pending/offline jobs or existing legacy B2 `.ht.clde2`/`.st.clde2` objects.
 */
export async function runDeliveryCleanup() {
  const jobsCol = await col('delivery_jobs');
  const now = new Date();
  const ackCutoff = new Date(Date.now() - SAFETY_AFTER_ACK_MS);
  const incompleteCutoff = new Date(Date.now() - INCOMPLETE_UPLOAD_TTL_MS);

  let cleanedDelivered = 0;
  let cleanedExpired = 0;
  let abortedMultiparts = 0;

  // 1. Clean up verified DELIVERED jobs after safety window
  const deliveredJobs = await jobsCol
    .find({
      status: 'DELIVERED',
      staging_cleaned: { $ne: true },
      delivered_at: { $lt: ackCutoff },
    })
    .toArray();

  for (const job of deliveredJobs) {
    const provider = getProviderInstance(job.provider);
    if (!provider || !job.object_key) {
      await jobsCol.updateOne({ id: job.id }, { $set: { staging_cleaned: true, updated_at: now } });
      continue;
    }
    const deleted = await provider.deleteObject(job.object_key);
    if (deleted) {
      await jobsCol.updateOne(
        { id: job.id },
        { $set: { staging_cleaned: true, cleaned_at: now, updated_at: now } }
      );
      cleanedDelivered += 1;
    }
  }

  // 2. Clean up expired staging jobs (past 7-day retention)
  const expiredJobs = await jobsCol
    .find({
      status: { $in: ['STAGED', 'WAITING_FOR_AGENT', 'FAILED_RETRYABLE', 'FAILED_PERMANENT'] },
      expires_at: { $lt: now },
      staging_cleaned: { $ne: true },
    })
    .toArray();

  for (const job of expiredJobs) {
    const provider = getProviderInstance(job.provider);
    const deleted = provider && job.object_key ? await provider.deleteObject(job.object_key) : true;
    if (deleted) {
      await jobsCol.updateOne(
        { id: job.id },
        { $set: { status: 'EXPIRED', staging_cleaned: true, cleaned_at: now, updated_at: now } }
      );
      cleanedExpired += 1;
    }
  }

  // 3. Abort abandoned incomplete uploads older than 24h
  const abandonedUploads = await jobsCol
    .find({
      status: { $in: ['WAITING_UPLOAD', 'UPLOADING_TO_STAGING'] },
      created_at: { $lt: incompleteCutoff },
      staging_cleaned: { $ne: true },
    })
    .toArray();

  for (const job of abandonedUploads) {
    const provider = getProviderInstance(job.provider);
    if (provider && job.multipart_upload_id && typeof provider.abortMultipart === 'function') {
      await provider.abortMultipart({ objectKey: job.object_key, uploadId: job.multipart_upload_id });
    }
    await jobsCol.updateOne(
      { id: job.id },
      { $set: { status: 'EXPIRED', staging_cleaned: true, last_error: 'Abandoned incomplete upload expired', updated_at: now } }
    );
    abortedMultiparts += 1;
  }

  return { cleanedDelivered, cleanedExpired, abortedMultiparts };
}
