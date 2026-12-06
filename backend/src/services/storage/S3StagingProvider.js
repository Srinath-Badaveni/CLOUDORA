import { ObjectStorageProvider, presignS3Url } from './ObjectStorageProvider.js';
import { recordProviderRequest } from './TigrisStorageProvider.js';

/**
 * Shared S3-compatible object storage provider using AWS SigV4 presigned URLs.
 */
export class S3StagingProvider extends ObjectStorageProvider {
  constructor(name, cfg) {
    super(name);
    this.cfg = cfg || {};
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
    await recordProviderRequest(this.name, 'A', 1);
    return this._presign('PUT', objectKey, expiresSec);
  }

  async initMultipart({ objectKey }) {
    await recordProviderRequest(this.name, 'A', 1);
    const url = this._presign('POST', objectKey, 300, { uploads: '' });
    const resp = await fetch(url, { method: 'POST' });
    const xml = await resp.text();
    if (!resp.ok) {
      throw new Error(`${this.name} multipart init failed (${resp.status}): ${xml.slice(0, 200)}`);
    }
    const match = xml.match(/<UploadId>([^<]+)<\/UploadId>/);
    if (!match) {
      throw new Error(`${this.name} multipart init missing UploadId`);
    }
    return { uploadId: match[1] };
  }

  async presignPart({ objectKey, uploadId, partNumber, expiresSec = 900 }) {
    await recordProviderRequest(this.name, 'A', 1);
    return this._presign('PUT', objectKey, expiresSec, {
      partNumber: String(partNumber),
      uploadId,
    });
  }

  async completeMultipart({ objectKey, uploadId, parts }) {
    await recordProviderRequest(this.name, 'A', 1);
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
      throw new Error(`${this.name} completeMultipart failed (${resp.status}): ${txt.slice(0, 200)}`);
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
    await recordProviderRequest(this.name, 'B', 1);
    return this._presign('GET', objectKey, expiresSec);
  }

  async headObject(objectKey) {
    if (!this.isConfigured() || !objectKey) return { exists: false, size: 0 };
    await recordProviderRequest(this.name, 'B', 1);
    const url = this._presign('HEAD', objectKey, 120);
    const resp = await fetch(url, { method: 'HEAD' });
    if (resp.status === 404) return { exists: false, size: 0 };
    if (!resp.ok) throw new Error(`${this.name} HEAD failed (${resp.status})`);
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
