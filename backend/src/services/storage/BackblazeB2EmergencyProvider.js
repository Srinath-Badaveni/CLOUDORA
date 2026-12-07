import { config } from '../../config.js';
import { deleteB2Object, isB2Configured, presignB2Url } from '../b2Storage.js';
import { ObjectStorageProvider } from './ObjectStorageProvider.js';
import { recordProviderRequest } from './TigrisStorageProvider.js';

/**
 * Isolated emergency offline-sharing fallback using Backblaze B2.
 * Uses a dedicated `emergency-staging/` prefix and NEVER touches existing B2 objects/prefixes.
 * Disabled unless ENABLE_B2_OFFLINE_SHARING_FALLBACK=true.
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
    if (!String(objectKey).startsWith('emergency-staging/')) {
      throw new Error('B2 emergency provider restricted to emergency-staging/ prefix');
    }
    await recordProviderRequest('b2_emergency', 'A', 1);
    return presignB2Url({ method: 'PUT', objectKey, expiresSec, overrideConfig: this.overrideConfig });
  }

  async presignDownload({ objectKey, expiresSec = 900 }) {
    if (!String(objectKey).startsWith('emergency-staging/')) {
      throw new Error('B2 emergency provider restricted to emergency-staging/ prefix');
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
    if (!String(objectKey).startsWith('emergency-staging/')) {
      return false;
    }
    return deleteB2Object(objectKey, this.overrideConfig);
  }
}
