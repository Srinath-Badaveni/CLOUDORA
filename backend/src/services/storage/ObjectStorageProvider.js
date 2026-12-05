import crypto from 'crypto';

function hmacSha256(key, data) {
  return crypto.createHmac('sha256', key).update(data).digest();
}

function sha256Hex(data) {
  return crypto.createHash('sha256').update(data).digest('hex');
}

function encodeS3Path(key) {
  return String(key)
    .replace(/^\/+/, '')
    .split('/')
    .map((seg) => encodeURIComponent(seg))
    .join('/');
}

/**
 * Generates an AWS SigV4 presigned URL for any S3-compatible provider (Tigris or Backblaze B2)
 * using Node's built-in crypto module (zero external SDK memory overhead).
 */
export function presignS3Url({
  method = 'GET',
  endpoint,
  region = 'auto',
  bucket,
  accessKeyId,
  secretAccessKey,
  objectKey,
  expiresSec = 900,
  extraQuery = {},
}) {
  const clean = (v) => String(v || '').trim().replace(/^["']|["']$/g, '');
  const ep = clean(endpoint).replace(/\/+$/, '');
  const reg = clean(region) || 'auto';
  const bkt = clean(bucket);
  const keyId = clean(accessKeyId);
  const secret = clean(secretAccessKey);

  if (!ep || !bkt || !keyId || !secret) {
    throw Object.assign(new Error('Object storage provider is not configured'), {
      status: 503,
      code: 'STORAGE_NOT_CONFIGURED',
    });
  }

  const baseUrl = new URL(ep.startsWith('http') ? ep : `https://${ep}`);
  const host = baseUrl.host;
  const canonicalUri = `/${encodeURIComponent(bkt)}/${encodeS3Path(objectKey)}`;
  const cleanMethod = method.toUpperCase();

  const now = new Date();
  const amzDate = now.toISOString().replace(/[:-]|\.\d{3}/g, '');
  const dateStamp = amzDate.slice(0, 8);
  const credentialScope = `${dateStamp}/${reg}/s3/aws4_request`;

  const params = new URLSearchParams([
    ['X-Amz-Algorithm', 'AWS4-HMAC-SHA256'],
    ['X-Amz-Credential', `${keyId}/${credentialScope}`],
    ['X-Amz-Date', amzDate],
    ['X-Amz-Expires', String(Math.min(604800, Math.max(60, expiresSec)))],
    ['X-Amz-SignedHeaders', 'host'],
  ]);
  for (const [k, v] of Object.entries(extraQuery || {})) {
    if (v !== undefined && v !== null && v !== '') {
      params.append(k, String(v));
    }
  }
  params.sort();
  const canonicalQuery = params.toString();

  const canonicalRequest = [
    cleanMethod,
    canonicalUri,
    canonicalQuery,
    `host:${host}\n`,
    'host',
    'UNSIGNED-PAYLOAD',
  ].join('\n');

  const stringToSign = [
    'AWS4-HMAC-SHA256',
    amzDate,
    credentialScope,
    sha256Hex(canonicalRequest),
  ].join('\n');

  const kDate = hmacSha256(`AWS4${secret}`, dateStamp);
  const kRegion = hmacSha256(kDate, reg);
  const kService = hmacSha256(kRegion, 's3');
  const kSigning = hmacSha256(kService, 'aws4_request');
  const signature = crypto.createHmac('sha256', kSigning).update(stringToSign).digest('hex');

  return `${baseUrl.origin}${canonicalUri}?${canonicalQuery}&X-Amz-Signature=${signature}`;
}

/**
 * Base contract for temporary staging providers (Tigris primary, B2 emergency fallback).
 */
export class ObjectStorageProvider {
  constructor(name) {
    this.name = name;
  }

  isConfigured() {
    return false;
  }

  async presignUpload(/* { objectKey, expiresSec, contentLength } */) {
    throw new Error(`${this.name}: presignUpload not implemented`);
  }

  async initMultipart(/* { objectKey } */) {
    throw new Error(`${this.name}: initMultipart not implemented`);
  }

  async presignPart(/* { objectKey, uploadId, partNumber, expiresSec } */) {
    throw new Error(`${this.name}: presignPart not implemented`);
  }

  async completeMultipart(/* { objectKey, uploadId, parts } */) {
    throw new Error(`${this.name}: completeMultipart not implemented`);
  }

  async abortMultipart(/* { objectKey, uploadId } */) {
    throw new Error(`${this.name}: abortMultipart not implemented`);
  }

  async presignDownload(/* { objectKey, expiresSec } */) {
    throw new Error(`${this.name}: presignDownload not implemented`);
  }

  async headObject(/* objectKey */) {
    throw new Error(`${this.name}: headObject not implemented`);
  }

  async deleteObject(/* objectKey */) {
    throw new Error(`${this.name}: deleteObject not implemented`);
  }
}
