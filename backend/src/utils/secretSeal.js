import crypto from 'crypto';
import { config } from '../config.js';

function getSealKey() {
  const material = String(
    config.cloudCredSecret || config.sessionSecret || 'dev-insecure-cloud-seal-key'
  );
  return crypto.createHash('sha256').update(`cloudora:cred-seal:v1:${material}`).digest();
}

/**
 * Encrypts sensitive OAuth refresh tokens or user-supplied cloud storage keys
 * before storing them in MongoDB.
 */
export function sealSecret(plaintext) {
  const value = String(plaintext || '');
  if (!value) return '';
  const key = getSealKey();
  const iv = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv('aes-256-gcm', key, iv);
  const enc = Buffer.concat([cipher.update(value, 'utf8'), cipher.final()]);
  const tag = cipher.getAuthTag();
  return Buffer.concat([iv, tag, enc]).toString('base64url');
}

export function unsealSecret(sealed) {
  const rawStr = String(sealed || '').trim();
  if (!rawStr) return '';
  const buf = Buffer.from(rawStr, 'base64url');
  if (buf.length <= 28) return '';
  const iv = buf.subarray(0, 12);
  const tag = buf.subarray(12, 28);
  const ciphertext = buf.subarray(28);
  const key = getSealKey();
  const decipher = crypto.createDecipheriv('aes-256-gcm', key, iv);
  decipher.setAuthTag(tag);
  return Buffer.concat([decipher.update(ciphertext), decipher.final()]).toString('utf8');
}
