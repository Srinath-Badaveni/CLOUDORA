import crypto from 'crypto';
import { config } from '../config.js';

function deriveAesKey(secret) {
  return crypto.createHash('sha256').update(`cloudora-box:${secret}`).digest();
}

export function encryptSecret(plaintext) {
  const iv = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv('aes-256-gcm', deriveAesKey(config.sessionSecret), iv);
  const encrypted = Buffer.concat([cipher.update(String(plaintext), 'utf8'), cipher.final()]);
  const tag = cipher.getAuthTag();
  return `${iv.toString('hex')}:${tag.toString('hex')}:${encrypted.toString('hex')}`;
}

function decryptWithSecret(payload, secret) {
  const parts = String(payload || '').split(':');
  if (parts.length !== 3) throw new Error('Invalid encrypted payload');
  const [ivHex, tagHex, dataHex] = parts;
  const decipher = crypto.createDecipheriv('aes-256-gcm', deriveAesKey(secret), Buffer.from(ivHex, 'hex'));
  decipher.setAuthTag(Buffer.from(tagHex, 'hex'));
  const decrypted = Buffer.concat([decipher.update(Buffer.from(dataHex, 'hex')), decipher.final()]);
  return decrypted.toString('utf8');
}

export function decryptSecret(payload) {
  try {
    return decryptWithSecret(payload, config.sessionSecret);
  } catch (err) {
    const prev = process.env.PREVIOUS_SESSION_SECRET;
    if (prev && prev !== config.sessionSecret) {
      return decryptWithSecret(payload, prev);
    }
    throw err;
  }
}
