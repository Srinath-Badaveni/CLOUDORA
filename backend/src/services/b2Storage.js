import crypto from 'crypto';
import { config } from '../config.js';

function hmacSha256(key, data) {
  return crypto.createHmac('sha256', key).update(data).digest();
}

function sha256Hex(data) {
  return crypto.createHash('sha256').update(data).digest('hex');
}

function encodeS3Path(key) {
  return key
    .split('/')
    .map((seg) => encodeURIComponent(seg))
    .join('/');
}

export function isB2Configured() {
  const { endpoint, region, bucket, keyId, applicationKey } = config.b2;
  return Boolean(endpoint && region && bucket && keyId && applicationKey);
}

/**
 * Generates an AWS SigV4 presigned URL for Backblaze B2 S3-compatible API
 * using only Node built-in crypto (zero external SDK overhead on Render Free).
 */
export function presignB2Url({
  method = 'GET',
  objectKey,
  expiresSec = 900,
  overrideConfig = null,
}) {
  const rawB2 = overrideConfig || config.b2;
  const cleanVal = (v) => String(v || '').trim().replace(/^["']|["']$/g, '');
  const b2 = {
    endpoint: cleanVal(rawB2.endpoint).replace(/\/+$/, ''),
    region: cleanVal(rawB2.region),
    bucket: cleanVal(rawB2.bucket),
    keyId: cleanVal(rawB2.keyId),
    applicationKey: cleanVal(rawB2.applicationKey),
  };
  if (!b2.endpoint || !b2.region || !b2.bucket || !b2.keyId || !b2.applicationKey) {
    throw Object.assign(new Error('Backblaze B2 is not configured'), { status: 503, code: 'B2_NOT_CONFIGURED' });
  }

  const cleanMethod = method.toUpperCase();
  let baseUrl;
  try {
    baseUrl = new URL(b2.endpoint.startsWith('http') ? b2.endpoint : `https://${b2.endpoint}`);
  } catch {
    throw Object.assign(new Error(`Invalid B2_ENDPOINT URL: ${b2.endpoint}`), { status: 500, code: 'B2_INVALID_ENDPOINT' });
  }
  const host = baseUrl.host;
  const cleanKey = String(objectKey).replace(/^\/+/, '');
  const canonicalUri = `/${encodeURIComponent(b2.bucket)}/${encodeS3Path(cleanKey)}`;

  const now = new Date();
  const amzDate = now.toISOString().replace(/[:-]|\.\d{3}/g, '');
  const dateStamp = amzDate.slice(0, 8);
  const credentialScope = `${dateStamp}/${b2.region}/s3/aws4_request`;
  const credential = `${b2.keyId}/${credentialScope}`;

  const queryParams = new URLSearchParams([
    ['X-Amz-Algorithm', 'AWS4-HMAC-SHA256'],
    ['X-Amz-Credential', credential],
    ['X-Amz-Date', amzDate],
    ['X-Amz-Expires', String(Math.min(604800, Math.max(60, expiresSec)))],
    ['X-Amz-SignedHeaders', 'host'],
  ]);
  queryParams.sort();
  const canonicalQuery = queryParams.toString();

  const canonicalHeaders = `host:${host}\n`;
  const canonicalRequest = [
    cleanMethod,
    canonicalUri,
    canonicalQuery,
    canonicalHeaders,
    'host',
    'UNSIGNED-PAYLOAD',
  ].join('\n');

  const stringToSign = [
    'AWS4-HMAC-SHA256',
    amzDate,
    credentialScope,
    sha256Hex(canonicalRequest),
  ].join('\n');

  const kDate = hmacSha256(`AWS4${b2.applicationKey}`, dateStamp);
  const kRegion = hmacSha256(kDate, b2.region);
  const kService = hmacSha256(kRegion, 's3');
  const kSigning = hmacSha256(kService, 'aws4_request');
  const signature = crypto.createHmac('sha256', kSigning).update(stringToSign).digest('hex');

  return `${baseUrl.origin}${canonicalUri}?${canonicalQuery}&X-Amz-Signature=${signature}`;
}

export async function deleteB2Object(objectKey, overrideConfig = null) {
  if (!overrideConfig && !isB2Configured()) return false;
  if (!objectKey) return false;
  try {
    const url = presignB2Url({ method: 'DELETE', objectKey, expiresSec: 120, overrideConfig });
    const resp = await fetch(url, { method: 'DELETE' });
    return resp.ok || resp.status === 404;
  } catch (err) {
    console.warn('[B2] Failed to delete object:', objectKey, err.message);
    return false;
  }
}
