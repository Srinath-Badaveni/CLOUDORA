import { config } from '../../config.js';
import { deleteB2Object, isB2Configured, presignB2Url } from '../b2Storage.js';
import { ObjectStorageProvider } from './ObjectStorageProvider.js';
import { recordProviderRequest } from './TigrisStorageProvider.js';

const ALLOWED_B2_PREFIXES = ['emergency-staging/', 'cache/', 'video-cache/', 'video-stage/'];

function isAllowedB2Key(objectKey, allowLegacyClde2 = false) {
  const key = String(objectKey || '');
  if (!key || key.includes('..')) return false;
  if (ALLOWED_B2_PREFIXES.some((p) => key.startsWith(p))) return true;
  if (allowLegacyClde2 && /^[a-zA-Z0-9_-]+\/[a-zA-Z0-9_-]+\/[^/]+\.clde2$/.test(key)) return true;
  return false;
}

/**
 * Backblaze B2 storage provider supporting isolated `emergency-staging/`, `cache/`,
 * `video-cache/`, and `video-stage/` prefixes (plus legacy `.clde2` read/delete).
 */
export class BackblazeB2EmergencyProvider extends ObjectStorageProvider {
  constructor(override = null) {
    super('b2_emergency');
    this.overrideConfig = override || null;
  }

  isEnabled() {
    if (this.overrideConfig) return this.isConfigured();
    return Boolean(config.staging.enableB2OfflineSharingFallback && isB2Configured());
  }

  isConfigured() {
    if (this.overrideConfig) {
      const { endpoint, region, bucket, keyId, applicationKey } = this.overrideConfig;
      return Boolean(endpoint && region && bucket && keyId && applicationKey);
    }
    return isB2Configured();
  }

  async presignUpload({ objectKey, expiresSec = 900 }) {
    if (!isAllowedB2Key(objectKey)) {
      throw new Error('B2 provider restricted to Cloudora managed prefixes');
    }
    await recordProviderRequest('b2_emergency', 'A', 1);
    return presignB2Url({ method: 'PUT', objectKey, expiresSec, overrideConfig: this.overrideConfig });
  }

  async presignDownload({ objectKey, expiresSec = 900 }) {
    if (!isAllowedB2Key(objectKey, true)) {
      throw new Error('B2 provider restricted to Cloudora managed prefixes');
    }
    await recordProviderRequest('b2_emergency', 'B', 1);
    return presignB2Url({ method: 'GET', objectKey, expiresSec, overrideConfig: this.overrideConfig });
  }

  async headObject(objectKey) {
    if (!this.isConfigured() || !objectKey) return { exists: false, size: 0 };
    const url = presignB2Url({ method: 'HEAD', objectKey, expiresSec: 120, overrideConfig: this.overrideConfig });
    const resp = await fetch(url, { method: 'HEAD' });
    if (resp.status === 404) return { exists: false, size: 0 };
    if (!resp.ok) throw new Error(`B2 emergency HEAD failed (${resp.status})`);
    return {
      exists: true,
      size: Number(resp.headers.get('content-length') || 0),
      etag: resp.headers.get('etag') || null,
    };
  }

  async deleteObject(objectKey) {
    if (!isAllowedB2Key(objectKey, true)) {
      return false;
    }
    return deleteB2Object(objectKey, this.overrideConfig);
  }
}
