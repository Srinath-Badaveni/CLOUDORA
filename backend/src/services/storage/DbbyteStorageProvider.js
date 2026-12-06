import { config } from '../../config.js';
import { S3StagingProvider } from './S3StagingProvider.js';

export class DbbyteStorageProvider extends S3StagingProvider {
  constructor(override = null) {
    super('dbbyte', override || config.dbbyte);
  }
}
