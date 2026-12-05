import { config } from '../../config.js';
import { col } from '../../db/mongo.js';
import { ObjectStorageProvider, presignS3Url } from './ObjectStorageProvider.js';

function monthKey() {
  const d = new Date();
  return `${d.getUTCFullYear()}-${String(d.getUTCMonth() + 1).padStart(2, '0')}`;
}

export async function recordProviderRequest(providerName, requestClass, count = 1) {
  try {
    const usageCol = await col('storage_provider_usage');
    const id = `${providerName}:${monthKey()}`;
    const existing = await usageCol.findOne({ id });
    if (!existing) {
      await usageCol.updateOne(
        { id },
        {
          $setOnInsert: {
            id,
            provider: providerName,
            month: monthKey(),
            class_a_requests: requestClass === 'A' ? count : 0,
            class_b_requests: requestClass === 'B' ? count : 0,
            updated_at: new Date(),
          },
        },
        { upsert: true }
      );
    } else {
      const nextA = (existing.class_a_requests || 0) + (requestClass === 'A' ? count : 0);
      const nextB = (existing.class_b_requests || 0) + (requestClass === 'B' ? count : 0);
      await usageCol.updateOne(
        { id },
        { $set: { class_a_requests: nextA, class_b_requests: nextB, updated_at: new Date() } }
      );
    }
  } catch {
    // Non-fatal telemetry failure
  }
}

export class TigrisStorageProvider extends ObjectStorageProvider {
  constructor(override = null) {
    super('tigris');
    this.cfg = override || config.tigris;
  }

  isConfigured() {
    const { endpoint, bucket, accessKeyId, secretAccessKey } = this.cfg;
    return Boolean(endpoint && bucket && accessKeyId && secretAccessKey);
  }

  _presign(method, objectKey, expiresSec = 900, extraQuery = {}) {
    return presignS3Url({
      method,
      endpoint: this.cfg.endpoint,
      region: this.cfg.region || 'auto',
      bucket: this.cfg.bucket,
      accessKeyId: this.cfg.accessKeyId,
      secretAccessKey: this.cfg.secretAccessKey,
      objectKey,
      expiresSec,
      extraQuery,
    });
  }

  async presignUpload({ objectKey, expiresSec = 900 }) {
    await recordProviderRequest('tigris', 'A', 1);
    return this._presign('PUT', objectKey, expiresSec);
  }

  async initMultipart({ objectKey }) {
    await recordProviderRequest('tigris', 'A', 1);
    const url = this._presign('POST', objectKey, 300, { uploads: '' });
    const resp = await fetch(url, { method: 'POST' });
    const xml = await resp.text();
    if (!resp.ok) {
      throw new Error(`Tigris multipart init failed (${resp.status}): ${xml.slice(0, 200)}`);
    }
    const match = xml.match(/<UploadId>([^<]+)<\/UploadId>/);
    if (!match) {
      throw new Error('Tigris multipart init missing UploadId');
    }
    return { uploadId: match[1] };
  }

  async presignPart({ objectKey, uploadId, partNumber, expiresSec = 900 }) {
    await recordProviderRequest('tigris', 'A', 1);
    return this._presign('PUT', objectKey, expiresSec, {
      partNumber: String(partNumber),
      uploadId,
    });
  }

  async completeMultipart({ objectKey, uploadId, parts }) {
    await recordProviderRequest('tigris', 'A', 1);
    const url = this._presign('POST', objectKey, 300, { uploadId });
    const body = `<CompleteMultipartUpload>${parts
      .map((p) => `<Part><PartNumber>${Number(p.partNumber)}</PartNumber><ETag>${String(p.etag).replace(/[<>&]/g, '')}</ETag></Part>`)
      .join('')}</CompleteMultipartUpload>`;
    const resp = await fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/xml' },
      body,
    });
    if (!resp.ok) {
      const txt = await resp.text().catch(() => '');
      throw new Error(`Tigris completeMultipart failed (${resp.status}): ${txt.slice(0, 200)}`);
    }
    return { ok: true };
  }

  async abortMultipart({ objectKey, uploadId }) {
    if (!this.isConfigured() || !uploadId) return false;
    try {
      const url = this._presign('DELETE', objectKey, 120, { uploadId });
      const resp = await fetch(url, { method: 'DELETE' });
      return resp.ok || resp.status === 404;
    } catch {
      return false;
    }
  }

  async presignDownload({ objectKey, expiresSec = 900 }) {
    await recordProviderRequest('tigris', 'B', 1);
    return this._presign('GET', objectKey, expiresSec);
  }

  async headObject(objectKey) {
    if (!this.isConfigured() || !objectKey) return { exists: false, size: 0 };
    await recordProviderRequest('tigris', 'B', 1);
    const url = this._presign('HEAD', objectKey, 120);
    const resp = await fetch(url, { method: 'HEAD' });
    if (resp.status === 404) return { exists: false, size: 0 };
    if (!resp.ok) throw new Error(`Tigris HEAD failed (${resp.status})`);
    return {
      exists: true,
      size: Number(resp.headers.get('content-length') || 0),
      etag: resp.headers.get('etag') || null,
    };
  }

  async deleteObject(objectKey) {
    if (!this.isConfigured() || !objectKey) return false;
    try {
      const url = this._presign('DELETE', objectKey, 120);
      const resp = await fetch(url, { method: 'DELETE' });
      return resp.ok || resp.status === 404;
    } catch {
      return false;
    }
  }
}
